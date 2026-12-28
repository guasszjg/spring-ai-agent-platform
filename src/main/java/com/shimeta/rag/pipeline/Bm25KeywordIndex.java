package com.shimeta.rag.pipeline;

import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 知识库关键词检索：每个知识库在内存里建一份 BM25 倒排索引（中文按 jieba 分词）。
 * <p>
 * 不改数据库，不依赖 PostgreSQL 扩展。每次检索先查一下切片概况（数量、总长度、首尾 ID），
 * 有变化就重建，所以上传、删除、启停文档后不需要单独通知。单个知识库几千个切片时重建在百毫秒级。
 */
@Component
public class Bm25KeywordIndex {

    private static final Logger log = LoggerFactory.getLogger(Bm25KeywordIndex.class);

    static final double K1 = 1.2;
    static final double B = 0.75;

    private final KnowledgeDocumentChunkRepository chunkRepository;
    private final boolean enabled;
    private final double minRelativeScore;
    private double minCoverage = DEFAULT_MIN_COVERAGE;

    @org.springframework.beans.factory.annotation.Value("${app.rag.keyword.bm25-min-coverage:0.4}")
    public void setMinCoverage(double minCoverage) {
        this.minCoverage = Math.max(0, Math.min(1, minCoverage));
    }

    /** 混合检索时关键词结果的最低覆盖度（见 {@link Hit#coverage()}） */
    public double fusionMinCoverage() {
        return minCoverage;
    }
    private final Map<String, Index> indexes = new ConcurrentHashMap<>();

    @Autowired
    public Bm25KeywordIndex(KnowledgeDocumentChunkRepository chunkRepository,
                            @Value("${app.rag.keyword.bm25-enabled:true}") boolean enabled,
                            @Value("${app.rag.keyword.bm25-fusion-min-score:0.6}") double minRelativeScore) {
        this.chunkRepository = chunkRepository;
        this.enabled = enabled;
        this.minRelativeScore = Math.max(0, Math.min(1, minRelativeScore));
    }

    public Bm25KeywordIndex(KnowledgeDocumentChunkRepository chunkRepository, boolean enabled) {
        this(chunkRepository, enabled, 0.6);
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 混合检索时关键词结果只保留分数不低于最高分这个比例的切片。只命中问题里个别常见词的切片分数低，
     * 它们往往也在向量结果里，融合后会把只在关键词结果里排第一的切片挤下去（评测里「垫片追加」从第 1 掉到第 6）。
     * 0.6 是在 87 道评测题上比较 0.3 / 0.6 / 0.8 后选的。只看关键词时不过滤。
     */
    public double fusionMinScore() {
        return minRelativeScore;
    }

    /** 启动后在后台加载分词词典（约 70MB 内存、几秒），避免第一个提问等词典加载 */
    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        if (!enabled) {
            return;
        }
        Thread thread = new Thread(() -> {
            try {
                ChineseTokenizer.tokenize("知识库分词预热");
            } catch (Throwable e) {
                log.warn("BM25 tokenizer warm-up failed: {}", e.getMessage());
            }
        }, "bm25-warmup");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * 命中的切片 ID 和分数（最高分归一为 1），按分数从高到低。
     * coverage：问题里的词（按稀有程度加权）有多少出现在这个切片里，0～1。只命中「商场」这种到处都有的词时很低。
     */
    public record Hit(String id, double score, double coverage) {
        public Hit(String id, double score) {
            this(id, score, 1.0);
        }
    }

    /** 混合检索时关键词结果至少要覆盖问题里这么多（按稀有程度加权）的词，只命中背景词的切片不参与融合 */
    public static final double DEFAULT_MIN_COVERAGE = 0.4;

    public List<Hit> search(String knowledgeBaseId, String query, int limit) {
        if (!enabled || knowledgeBaseId == null || query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }
        Index index = currentIndex(knowledgeBaseId);
        if (index == null) {
            return List.of();
        }
        return index.search(ChineseTokenizer.tokenize(query), limit);
    }

    /**
     * 二次检索用的核心词（v2.3.0 第三批）：问题里在资料中出现、又不是到处都有（出现在不到 10% 的切片里）的词，按稀有程度取前 2 个。
     * 问题里有资料中完全没有、也拆不出子词的词时返回空：问的东西可能不在库里，不换个词硬找。
     */
    public List<String> coreTerms(String knowledgeBaseId, String query) {
        if (!enabled || knowledgeBaseId == null || query == null || query.isBlank()) {
            return List.of();
        }
        Index index = currentIndex(knowledgeBaseId);
        return index == null ? List.of() : index.coreTerms(ChineseTokenizer.tokenize(query));
    }

    /** 同时含有这些词的切片（二次检索），按 BM25 分数排序，最高分归一为 1 */
    public List<Hit> searchAll(String knowledgeBaseId, List<String> terms, int limit) {
        if (!enabled || knowledgeBaseId == null || terms == null || terms.isEmpty() || limit <= 0) {
            return List.of();
        }
        Index index = currentIndex(knowledgeBaseId);
        return index == null ? List.of() : index.searchAll(terms, limit);
    }

    /** 检索诊断：问题分出的词，以及长词拆出的子词（只列有拆分的） */
    public Map<String, List<String>> expansions(String knowledgeBaseId, String query) {
        Map<String, List<String>> out = new java.util.LinkedHashMap<>();
        if (!enabled || knowledgeBaseId == null || query == null || query.isBlank()) {
            return out;
        }
        Index index = currentIndex(knowledgeBaseId);
        for (String t : new LinkedHashSet<>(ChineseTokenizer.tokenize(query))) {
            List<String> subs = index == null ? List.of() : index.subTerms(t);
            out.put(t, subs);
        }
        return out;
    }

    private Index currentIndex(String kbId) {
        KnowledgeDocumentChunkRepository.ChunkFingerprint fp = chunkRepository.fingerprintByKnowledgeBaseId(kbId);
        String fingerprint = fp == null ? "0" : fp.getCount() + "|" + fp.getTotalLength() + "|" + fp.getMinId() + "|" + fp.getMaxId();
        if (fp == null || fp.getCount() == null || fp.getCount() == 0) {
            indexes.remove(kbId);
            return null;
        }
        Index existing = indexes.get(kbId);
        if (existing != null && existing.fingerprint.equals(fingerprint)) {
            return existing;
        }
        synchronized (this) {
            existing = indexes.get(kbId);
            if (existing != null && existing.fingerprint.equals(fingerprint)) {
                return existing;
            }
            long started = System.currentTimeMillis();
            List<KnowledgeDocumentChunkRepository.ChunkText> chunks = chunkRepository.findTextByKnowledgeBaseId(kbId);
            Index built = Index.build(fingerprint, chunks);
            indexes.put(kbId, built);
            log.info("BM25 index built for knowledge base {}: {} chunks, {} terms, {} ms",
                    kbId, built.ids.size(), built.postings.size(), System.currentTimeMillis() - started);
            return built;
        }
    }

    /** 一个知识库的倒排索引，建好后只读 */
    static final class Index {
        final String fingerprint;
        final List<String> ids = new ArrayList<>();
        final int[] docLengths;
        final double avgDocLength;
        final Map<String, int[][]> postings;

        private Index(String fingerprint, List<String> ids, int[] docLengths, Map<String, int[][]> postings) {
            this.fingerprint = fingerprint;
            this.ids.addAll(ids);
            this.docLengths = docLengths;
            this.postings = postings;
            long total = 0;
            for (int len : docLengths) {
                total += len;
            }
            this.avgDocLength = docLengths.length == 0 ? 0 : (double) total / docLengths.length;
        }

        static Index build(String fingerprint, List<? extends KnowledgeDocumentChunkRepository.ChunkText> chunks) {
            List<String> ids = new ArrayList<>(chunks.size());
            int[] lengths = new int[chunks.size()];
            Map<String, List<int[]>> raw = new HashMap<>();
            for (int doc = 0; doc < chunks.size(); doc++) {
                KnowledgeDocumentChunkRepository.ChunkText chunk = chunks.get(doc);
                ids.add(chunk.getId());
                List<String> tokens = ChineseTokenizer.tokenize(DocumentChunker.indexText(chunk.getContextTitle(), chunk.getContent()));
                lengths[doc] = tokens.size();
                Map<String, Integer> tf = new HashMap<>();
                for (String token : tokens) {
                    tf.merge(token, 1, Integer::sum);
                }
                for (Map.Entry<String, Integer> e : tf.entrySet()) {
                    raw.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).add(new int[]{doc, e.getValue()});
                }
            }
            Map<String, int[][]> postings = new HashMap<>(raw.size() * 2);
            raw.forEach((term, list) -> postings.put(term, list.toArray(new int[0][])));
            return new Index(fingerprint, ids, lengths, postings);
        }

        double idf(int df) {
            int n = ids.size();
            return Math.log(1 + (n - df + 0.5) / (df + 0.5));
        }

        /**
         * 三个字以上的词再拆出索引里有的短词：「火锅店」在资料里写成「火锅」「火锅/烤肉店」时，jieba 不会把问题里的「火锅店」拆开，
         * 这里补上「火锅」。只取不被更长子词包含的那些（「北京涮肉」有了就不再要「涮肉」）。原词也在索引里时，子词按一半算分。
         */
        List<String> subTerms(String term) {
            List<String> out = new ArrayList<>();
            if (term == null || term.length() < 3 || !hasCjk(term)) {
                return out;
            }
            for (int len = term.length() - 1; len >= 2; len--) {
                for (int i = 0; i + len <= term.length(); i++) {
                    String sub = term.substring(i, i + len);
                    if (!postings.containsKey(sub)) {
                        continue;
                    }
                    boolean covered = false;
                    for (String o : out) {
                        if (o.contains(sub)) {
                            covered = true;
                            break;
                        }
                    }
                    if (!covered) {
                        out.add(sub);
                    }
                }
            }
            return out;
        }

        static final double CORE_MAX_DF_RATIO = 0.1;
        /** 资料里没有也无所谓的口语词：不能据此判断「问的东西不在库里」 */
        static final java.util.Set<String> FILLERS = java.util.Set.of("我想", "我要", "想去", "请问", "找个", "一个", "想要", "想找", "一下", "帮我", "告诉",
                "知道", "可以", "能不能", "有没有", "哪里", "哪儿", "附近", "推荐", "一些", "东西", "什么", "怎么", "现在", "今天",
                "我们", "你们", "他们", "这个", "那个", "一起", "好吃", "好玩", "适合");

        List<String> coreTerms(List<String> queryTokens) {
            int n = ids.size();
            if (n == 0) {
                return List.of();
            }
            Map<String, Integer> df = new java.util.LinkedHashMap<>();
            for (String t : new LinkedHashSet<>(queryTokens)) {
                int[][] full = postings.get(t);
                if (full != null) {
                    df.put(t, full.length);
                    continue;
                }
                List<String> subs = subTerms(t);
                if (subs.isEmpty()) {
                    if (t.length() >= 2 && (hasCjk(t) || t.length() >= 3) && !FILLERS.contains(t)) {
                        return List.of();
                    }
                    continue;
                }
                for (String sub : subs) {
                    df.put(sub, postings.get(sub).length);
                }
            }
            return df.entrySet().stream()
                    .filter(e -> e.getValue() < Math.max(1, n * CORE_MAX_DF_RATIO))
                    .sorted(Map.Entry.comparingByValue())
                    .limit(2)
                    .map(Map.Entry::getKey)
                    .toList();
        }

        List<Hit> searchAll(List<String> terms, int limit) {
            int n = ids.size();
            double[] scores = new double[n];
            int[] matched = new int[n];
            int wanted = 0;
            for (String term : new LinkedHashSet<>(terms)) {
                int[][] list = postings.get(term);
                if (list == null) {
                    return List.of();
                }
                wanted++;
                java.util.Set<Integer> docs = new java.util.HashSet<>();
                addScores(list, idf(list.length), 1.0, scores, docs);
                for (int d : docs) {
                    matched[d]++;
                }
            }
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (matched[i] == wanted && scores[i] > 0) {
                    order.add(i);
                }
            }
            if (order.isEmpty()) {
                return List.of();
            }
            order.sort((a, b) -> Double.compare(scores[b], scores[a]));
            double top = scores[order.get(0)];
            List<Hit> hits = new ArrayList<>();
            for (int i = 0; i < order.size() && hits.size() < limit; i++) {
                hits.add(new Hit(ids.get(order.get(i)), scores[order.get(i)] / top, 1.0));
            }
            return hits;
        }

        private static boolean hasCjk(String s) {
            for (int i = 0; i < s.length(); i++) {
                if (Character.UnicodeScript.of(s.charAt(i)) == Character.UnicodeScript.HAN) {
                    return true;
                }
            }
            return false;
        }

        List<Hit> search(List<String> queryTokens, int limit) {
            int n = ids.size();
            if (n == 0 || queryTokens.isEmpty()) {
                return List.of();
            }
            double[] scores = new double[n];
            // 每个切片命中的「问题词」的稀有程度之和（覆盖度的分子），分母是全部问题词的稀有程度之和
            double[] matchedWeight = new double[n];
            double totalWeight = 0;
            boolean any = false;
            double missingIdf = idf(0);
            for (String term : new LinkedHashSet<>(queryTokens)) {
                int[][] full = postings.get(term);
                List<String> subs = subTerms(term);
                // 这个问题词的权重：原词在索引里按原词算；不在时按拆出的子词里最稀有的算；都没有时按「最稀有」算（资料里没有这个词，说明问的东西可能不在库里）
                double termWeight = full != null ? idf(full.length) : missingIdf;
                if (full == null && !subs.isEmpty()) {
                    termWeight = 0;
                    for (String sub : subs) {
                        termWeight = Math.max(termWeight, idf(postings.get(sub).length));
                    }
                }
                totalWeight += termWeight;
                java.util.Set<Integer> matchedDocs = new java.util.HashSet<>();
                if (full != null) {
                    any = true;
                    addScores(full, idf(full.length), 1.0, scores, matchedDocs);
                }
                for (String sub : subs) {
                    int[][] list = postings.get(sub);
                    any = true;
                    addScores(list, idf(list.length), full != null ? 0.5 : 1.0, scores, matchedDocs);
                }
                for (int doc : matchedDocs) {
                    matchedWeight[doc] += termWeight;
                }
            }
            if (!any) {
                return List.of();
            }
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (scores[i] > 0) {
                    order.add(i);
                }
            }
            order.sort((a, b) -> {
                int c = Double.compare(scores[b], scores[a]);
                return c != 0 ? c : Objects.compare(ids.get(a), ids.get(b), String::compareTo);
            });
            double top = scores[order.get(0)];
            List<Hit> hits = new ArrayList<>(Math.min(limit, order.size()));
            for (int i = 0; i < order.size() && hits.size() < limit; i++) {
                int doc = order.get(i);
                double coverage = totalWeight > 0 ? Math.min(1.0, matchedWeight[doc] / totalWeight) : 0;
                hits.add(new Hit(ids.get(doc), scores[doc] / top, Math.round(coverage * 1000) / 1000.0));
            }
            return hits;
        }

        private void addScores(int[][] list, double idf, double factor, double[] scores, java.util.Set<Integer> matched) {
            for (int[] p : list) {
                int doc = p[0];
                double tf = p[1];
                double norm = 1 - B + B * (avgDocLength > 0 ? docLengths[doc] / avgDocLength : 1);
                scores[doc] += factor * idf * (tf * (K1 + 1)) / (tf + K1 * norm);
                matched.add(doc);
            }
        }
    }
}
