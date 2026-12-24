package com.shimeta.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.EmbeddingConfig;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * FAQ 优先直答：用户问题与知识库里的 FAQ 问题匹配得足够准时，直接返回 FAQ 标准答案，不调用模型。
 * <p>
 * 匹配顺序：
 * <ol>
 *   <li>精确：问题规范化后相同（去空白和标点、不区分大小写和全角半角）。</li>
 *   <li>向量：只和 FAQ 的「问题」比（不含答案），相似度 ≥ 门槛，且明显高于第二名（差距 ≥ margin）。
 *       第二名答案与第一名相同时不算竞争。</li>
 *   <li>文字：向量没命中时，再看用户问题的字在 FAQ 问题里出现了多少。小向量模型对「迪奥在哪」这类短问法
 *       分不清「在哪」和「卖什么」，分数也够不上门槛；用户问题的每个字都出现在 FAQ 问题里、连续两字的组合
 *       至少一半也出现，且向量相似度不太低（≥ {@value #LEXICAL_MIN_SIMILARITY}）时命中。多条符合时取两字组合
 *       覆盖最多的，覆盖相同、答案不同且向量分数接近时交给模型。</li>
 *   <li>向量和文字匹配都要过数字一致性检查：用户问题和 FAQ 问题都带数字且不一样时不直答。</li>
 *   <li>都不满足：返回未命中，走正常流程。</li>
 * </ol>
 * FAQ 问题的向量在内存里按「FAQ ID + 问题文本 + 向量模型」缓存，问题或模型变了自动重算。
 * 没有激活向量模型、向量调用失败、FAQ 太多时只做精确匹配。
 */
@Service
public class FaqDirectAnswerService {

    private static final Logger log = LoggerFactory.getLogger(FaqDirectAnswerService.class);
    /** 一次请求里同步补算向量的 FAQ 数上限；超出时后台补算，这次只做精确匹配 */
    static final int SYNC_EMBED_LIMIT = 64;
    /** 参与向量匹配的 FAQ 数上限 */
    static final int MAX_VECTOR_FAQS = 3000;
    private static final int BATCH = 32;

    public static final String METHOD_EXACT = "exact";
    public static final String METHOD_VECTOR = "vector";
    public static final String METHOD_LEXICAL = "lexical";

    /** 文字匹配命中时向量相似度的下限，挡住字面相近但意思无关的问题 */
    static final double LEXICAL_MIN_SIMILARITY = 0.75;
    /** 文字匹配要求用户问题里连续两字的组合至少有这么多出现在 FAQ 问题里 */
    static final double LEXICAL_MIN_BIGRAM = 0.5;
    /** 规范化后少于这么多字的问题不做文字匹配（「迪奥」这种只有名称的问法交给模型） */
    static final int LEXICAL_MIN_CHARS = 3;

    /** 向量接口：modelKey 为 null 表示没有可用的向量模型 */
    public interface Embedder {
        String modelKey();

        List<float[]> embed(List<String> texts);
    }

    /** 命中结果 */
    public record Match(KnowledgeFaq faq, String method, double similarity, Double runnerUp,
                        List<String> images, List<String> videos) {
    }

    /**
     * 匹配结果：match 为空表示未命中，reason 说明原因，topSimilarity / topQuestion 便于调门槛。
     * technical 为 true 表示没能完整匹配（没有向量模型、向量调用失败、首次计算中、FAQ 太多、知识库不可用），
     * 这时即使设置了「没命中固定回答」也交给模型，避免本来能命中的问题被固定回答挡掉。
     */
    public record Outcome(Match match, String reason, Double topSimilarity, String topQuestion, int faqCount,
                          boolean technical) {
        public Outcome(Match match, String reason, Double topSimilarity, String topQuestion, int faqCount) {
            this(match, reason, topSimilarity, topQuestion, faqCount, false);
        }

        public boolean hit() {
            return match != null;
        }
    }

    private record CachedVec(String modelKey, String question, float[] vector) {
    }

    private final KnowledgeFaqRepository faqRepository;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final Embedder embedder;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final Map<String, CachedVec> cache = new ConcurrentHashMap<>();
    private final AtomicBoolean warming = new AtomicBoolean(false);
    private final ExecutorService warmer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "faq-direct-warmup");
        t.setDaemon(true);
        return t;
    });

    @Value("${app.faq-direct.margin:0.05}")
    private double margin = 0.05;

    @Autowired
    public FaqDirectAnswerService(KnowledgeFaqRepository faqRepository, KnowledgeBaseRepository knowledgeBaseRepository,
                                  @Autowired(required = false) EmbeddingConfigService embeddingConfigService) {
        this(faqRepository, knowledgeBaseRepository, activeModelEmbedder(embeddingConfigService));
    }

    FaqDirectAnswerService(KnowledgeFaqRepository faqRepository, KnowledgeBaseRepository knowledgeBaseRepository,
                           Embedder embedder) {
        this.faqRepository = faqRepository;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.embedder = embedder;
    }

    void setMargin(double margin) {
        this.margin = margin;
    }

    /**
     * 精确匹配用的规范化：在导入查重规则之上再去掉标点和符号，「三丽鸥在哪？」与「三丽鸥 在哪」视为相同。
     * 数字里的小数点、负号和百分号保留，「0.5元」与「05元」、「-1层」与「1层」不算相同。
     */
    static String directKey(String question) {
        String k = FaqImportService.questionKey(question);
        k = k.replaceAll("(?<=\\d)\\.(?=\\d)", "\uE000")
                .replaceAll("(?<![\\p{L}\\p{N}])-(?=\\d)", "\uE001")
                .replace("%", "\uE002");
        k = k.replaceAll("[\\p{P}\\p{S}\\s]+", "");
        return k.replace('\uE000', '.').replace('\uE001', '-').replace('\uE002', '%');
    }

    /** 含汉字数字但不表示数量的常用词，取数字前先去掉 */
    private static final List<String> NON_NUMERIC_WORDS = List.of(
            "一下", "一起", "一样", "一些", "一般", "一直", "一定", "一共", "一切", "一旦", "一边", "一会",
            "一致", "一律", "一键", "一体", "统一", "唯一", "万一", "之一", "万象");
    private static final Pattern NUMBER = Pattern.compile(
            "((?<![\\p{L}\\p{N}.])-)?\\d+(?:\\.\\d+)?|[零一二两三四五六七八九十百千万]+|半");

    /**
     * 问题里的数字（阿拉伯数字、小数、负数和汉字数字统一换成数值），用于数字一致性检查。
     * 「一元」与「1元」都得到 1；单独的「百 / 千 / 万」不算数字。
     */
    static Set<String> numbers(String question) {
        Set<String> out = new LinkedHashSet<>();
        if (question == null || question.isBlank()) {
            return out;
        }
        String s = FaqImportService.questionKey(question);
        for (String w : NON_NUMERIC_WORDS) {
            s = s.replace(w, " ");
        }
        Matcher m = NUMBER.matcher(s);
        while (m.find()) {
            String t = m.group();
            BigDecimal v;
            if ("半".equals(t)) {
                v = new BigDecimal("0.5");
            } else if (Character.isDigit(t.charAt(t.length() - 1))) {
                try {
                    v = new BigDecimal(t);
                } catch (NumberFormatException e) {
                    continue;
                }
            } else {
                if (t.chars().allMatch(c -> c == '百' || c == '千' || c == '万')) {
                    continue;
                }
                v = BigDecimal.valueOf(chineseNumber(t));
            }
            out.add(v.stripTrailingZeros().toPlainString());
        }
        return out;
    }

    private static long chineseNumber(String t) {
        long total = 0;
        long section = 0;
        long num = 0;
        for (char c : t.toCharArray()) {
            int d = "零一二三四五六七八九".indexOf(c);
            if (c == '两') {
                d = 2;
            }
            if (d >= 0) {
                num = d;
            } else if (c == '十') {
                section += (num == 0 ? 1 : num) * 10;
                num = 0;
            } else if (c == '百') {
                section += num * 100;
                num = 0;
            } else if (c == '千') {
                section += num * 1000;
                num = 0;
            } else if (c == '万') {
                total += (section + num) * 10000;
                section = 0;
                num = 0;
            }
        }
        return total + section + num;
    }

    /**
     * 数字一致性：用户问题和候选问题都带数字且数字不一样时不能直答（「消费10元」不能答「消费1元」的条目）。
     * 只有一边带数字时不拦，交给向量和文字匹配的其他条件判断。
     */
    static boolean numbersConsistent(String message, String faqQuestion) {
        Set<String> a = numbers(message);
        if (a.isEmpty()) {
            return true;
        }
        Set<String> b = numbers(faqQuestion);
        return b.isEmpty() || a.equals(b);
    }

    public Outcome match(List<String> knowledgeBaseIds, String message, double threshold) {
        if (message == null || message.isBlank() || knowledgeBaseIds == null || knowledgeBaseIds.isEmpty()) {
            return new Outcome(null, "没有问题或没有知识库", null, null, 0);
        }
        List<String> kbIds = activeKnowledgeBases(knowledgeBaseIds);
        if (kbIds.isEmpty()) {
            return new Outcome(null, "知识库不可用", null, null, 0, true);
        }
        List<KnowledgeFaq> faqs = faqRepository.findEnabledByKnowledgeBaseIds(kbIds).stream()
                .filter(f -> f.getQuestion() != null && !f.getQuestion().isBlank()
                        && f.getAnswer() != null && !f.getAnswer().isBlank())
                .toList();
        if (faqs.isEmpty()) {
            return new Outcome(null, "知识库里没有启用的 FAQ", null, null, 0);
        }

        String key = directKey(message);
        if (!key.isEmpty()) {
            for (KnowledgeFaq f : faqs) {
                if (key.equals(directKey(f.getQuestion()))) {
                    return new Outcome(toMatch(f, METHOD_EXACT, 1.0, null), "问题相同", 1.0, f.getQuestion(), faqs.size());
                }
            }
        }

        if (faqs.size() > MAX_VECTOR_FAQS) {
            return new Outcome(null, "FAQ 超过 " + MAX_VECTOR_FAQS + " 条，只做精确匹配", null, null, faqs.size(), true);
        }
        String modelKey;
        try {
            modelKey = embedder.modelKey();
        } catch (RuntimeException e) {
            modelKey = null;
        }
        if (modelKey == null) {
            return new Outcome(null, "没有激活的向量模型，只做精确匹配", null, null, faqs.size(), true);
        }

        List<KnowledgeFaq> missing = new ArrayList<>();
        for (KnowledgeFaq f : faqs) {
            CachedVec c = cache.get(f.getId());
            if (c == null || !modelKey.equals(c.modelKey()) || !f.getQuestion().equals(c.question())) {
                missing.add(f);
            }
        }
        try {
            if (missing.size() > SYNC_EMBED_LIMIT) {
                warmUpAsync(missing, modelKey);
                return new Outcome(null, "首次使用，正在后台计算 " + missing.size() + " 条 FAQ 问题向量，这次只做精确匹配",
                        null, null, faqs.size(), true);
            }
            embedInto(missing, modelKey);
            float[] q = normalize(embedder.embed(List.of(message.strip())).get(0));
            return rank(faqs, q, modelKey, threshold, message);
        } catch (RuntimeException e) {
            log.warn("FAQ 直答向量匹配失败，改走正常流程: {}", e.getMessage());
            return new Outcome(null, "向量匹配失败：" + e.getMessage(), null, null, faqs.size(), true);
        }
    }

    private record Scored(KnowledgeFaq faq, double score) {
    }

    private Outcome rank(List<KnowledgeFaq> faqs, float[] q, String modelKey, double threshold, String message) {
        Outcome vector = rankByVector(faqs, q, modelKey, threshold, message);
        if (vector.hit() || vector.technical()) {
            return vector;
        }
        Outcome lexical = rankByText(faqs, q, modelKey, message);
        return lexical != null ? lexical : vector;
    }

    private List<Scored> scoreAll(List<KnowledgeFaq> faqs, float[] q, String modelKey) {
        List<Scored> scored = new ArrayList<>();
        for (KnowledgeFaq f : faqs) {
            CachedVec c = cache.get(f.getId());
            if (c == null || !modelKey.equals(c.modelKey()) || c.vector().length != q.length) {
                continue;
            }
            scored.add(new Scored(f, dot(q, c.vector())));
        }
        return scored;
    }

    /** 文字匹配，没有符合条件的 FAQ 时返回 null */
    private Outcome rankByText(List<KnowledgeFaq> faqs, float[] q, String modelKey, String message) {
        String qk = lexicalKey(message);
        if (qk.codePointCount(0, qk.length()) < LEXICAL_MIN_CHARS) {
            return null;
        }
        record Cand(KnowledgeFaq faq, double score, double bigrams) {
        }
        List<Cand> cands = new ArrayList<>();
        for (Scored s : scoreAll(faqs, q, modelKey)) {
            if (s.score() < LEXICAL_MIN_SIMILARITY) {
                continue;
            }
            double[] cov = coverage(qk, lexicalKey(s.faq().getQuestion()));
            if (cov[0] >= 1.0 && cov[1] >= LEXICAL_MIN_BIGRAM && numbersConsistent(message, s.faq().getQuestion())) {
                cands.add(new Cand(s.faq(), s.score(), cov[1]));
            }
        }
        if (cands.isEmpty()) {
            return null;
        }
        cands.sort((a, b) -> a.bigrams() != b.bigrams() ? Double.compare(b.bigrams(), a.bigrams())
                : Double.compare(b.score(), a.score()));
        Cand best = cands.get(0);
        Cand rival = null;
        for (int i = 1; i < cands.size(); i++) {
            if (!sameAnswer(best.faq(), cands.get(i).faq())) {
                rival = cands.get(i);
                break;
            }
        }
        double top = round(best.score());
        if (rival != null && rival.bigrams() == best.bigrams() && best.score() - rival.score() < margin) {
            return new Outcome(null, "文字匹配有两条接近（「" + best.faq().getQuestion() + "」「" + rival.faq().getQuestion()
                    + "」），交给模型", top, best.faq().getQuestion(), faqs.size());
        }
        Double runnerUp = rival == null ? null : round(rival.score());
        return new Outcome(toMatch(best.faq(), METHOD_LEXICAL, top, runnerUp), "文字匹配，相似度 " + top,
                top, best.faq().getQuestion(), faqs.size());
    }

    /** 文字匹配前去掉的客套话和口头语（不影响意思）：句中任意位置出现都去掉，长的先去 */
    static final List<String> FILLER_ANYWHERE = List.of(
            "我想问一下", "帮我查一下", "帮我找一下", "帮我看一下", "麻烦问一下",
            "我想知道", "想问一下", "帮我看看", "帮我查查", "告诉我", "我想问");
    /** 只在开头去掉 */
    static final List<String> FILLER_PREFIXES = List.of(
            "打扰一下", "问一下", "请问", "你好", "您好", "麻烦你", "麻烦", "你知道", "您知道");
    /** 只在结尾去掉 */
    static final List<String> FILLER_SUFFIXES = List.of(
            "你知道吗", "您知道吗", "一下", "吗", "呢", "呀", "啊", "吧");

    /**
     * 文字匹配用的规范化：在精确匹配规则上去掉客套话和口头语（「请问」「告诉我」「……吗」），
     * 并统一「哪里 / 哪儿 / 什么地方」等说法。用户问题和 FAQ 问题按同一规则处理。
     */
    static String lexicalKey(String question) {
        String k = directKey(question == null ? "" : question);
        for (String f : FILLER_ANYWHERE) {
            k = k.replace(f, "");
        }
        boolean changed = true;
        while (changed && !k.isEmpty()) {
            changed = false;
            for (String p : FILLER_PREFIXES) {
                if (k.startsWith(p) && k.length() > p.length()) {
                    k = k.substring(p.length());
                    changed = true;
                }
            }
            for (String s : FILLER_SUFFIXES) {
                if (k.endsWith(s) && k.length() > s.length()) {
                    k = k.substring(0, k.length() - s.length());
                    changed = true;
                }
            }
        }
        return k.replace("什么地方", "哪").replace("哪里", "哪").replace("哪儿", "哪").replace("哪边", "哪");
    }

    /** 返回 {用户问题的字在 FAQ 问题里出现的比例, 用户问题连续两字组合在 FAQ 问题里出现的比例} */
    static double[] coverage(String query, String faqQuestion) {
        int[] cps = query.codePoints().toArray();
        if (cps.length == 0) {
            return new double[]{0, 0};
        }
        int chars = 0;
        for (int cp : cps) {
            if (faqQuestion.indexOf(cp) >= 0) {
                chars++;
            }
        }
        int pairs = cps.length - 1;
        int pairHits = 0;
        for (int i = 0; i < pairs; i++) {
            if (faqQuestion.contains(new String(cps, i, 2))) {
                pairHits++;
            }
        }
        return new double[]{(double) chars / cps.length, pairs == 0 ? 0 : (double) pairHits / pairs};
    }

    private Outcome rankByVector(List<KnowledgeFaq> faqs, float[] q, String modelKey, double threshold, String message) {
        List<Scored> scored = scoreAll(faqs, q, modelKey);
        if (scored.isEmpty()) {
            return new Outcome(null, "没有可比较的 FAQ 向量", null, null, faqs.size(), true);
        }
        scored.sort((a, b) -> Double.compare(b.score(), a.score()));
        KnowledgeFaq best = scored.get(0).faq();
        double bestScore = scored.get(0).score();
        // 第二名：答案与第一名不同的最高分（重复录入、答案相同的 FAQ 不算竞争）
        KnowledgeFaq second = null;
        double secondScore = -1;
        for (int i = 1; i < scored.size(); i++) {
            if (!sameAnswer(best, scored.get(i).faq())) {
                second = scored.get(i).faq();
                secondScore = scored.get(i).score();
                break;
            }
        }
        double top = round(bestScore);
        Double runnerUp = second == null ? null : round(secondScore);
        if (bestScore < threshold) {
            return new Outcome(null, "最高相似度 " + top + " 低于门槛 " + threshold, top, best.getQuestion(), faqs.size());
        }
        // 第一名数字对不上时不往下顺延，交给模型（不能拿低分的条目顶上）
        if (!numbersConsistent(message, best.getQuestion())) {
            return new Outcome(null, "问题里的数字和「" + best.getQuestion() + "」不一致，交给模型",
                    top, best.getQuestion(), faqs.size());
        }
        if (second != null && bestScore - secondScore < margin) {
            return new Outcome(null, "第一名 " + top + " 与第二名 " + runnerUp + " 太接近（「" + second.getQuestion() + "」），交给模型",
                    top, best.getQuestion(), faqs.size());
        }
        return new Outcome(toMatch(best, METHOD_VECTOR, top, runnerUp), "相似度 " + top, top, best.getQuestion(), faqs.size());
    }

    private static boolean sameAnswer(KnowledgeFaq a, KnowledgeFaq b) {
        return a != null && b != null && Objects.equals(a.getAnswer().strip(), b.getAnswer().strip());
    }

    private void embedInto(List<KnowledgeFaq> faqs, String modelKey) {
        for (int i = 0; i < faqs.size(); i += BATCH) {
            List<KnowledgeFaq> part = faqs.subList(i, Math.min(faqs.size(), i + BATCH));
            List<float[]> vectors = embedder.embed(part.stream().map(f -> f.getQuestion().strip()).toList());
            if (vectors == null || vectors.size() != part.size()) {
                throw new IllegalStateException("向量模型返回的条数与请求不一致");
            }
            for (int j = 0; j < part.size(); j++) {
                KnowledgeFaq f = part.get(j);
                cache.put(f.getId(), new CachedVec(modelKey, f.getQuestion(), normalize(vectors.get(j))));
            }
        }
    }

    /**
     * 服务启动后预先在后台计算这些知识库的 FAQ 问题向量，避免重启后第一次提问的一两分钟里只能精确匹配。
     * 没有向量模型或出错时只记日志，提问时照常按需补算。
     */
    public void prewarm(java.util.Collection<String> knowledgeBaseIds) {
        try {
            if (knowledgeBaseIds == null || knowledgeBaseIds.isEmpty()) {
                return;
            }
            List<String> kbIds = activeKnowledgeBases(List.copyOf(knowledgeBaseIds));
            if (kbIds.isEmpty()) {
                return;
            }
            String modelKey = embedder.modelKey();
            if (modelKey == null) {
                return;
            }
            List<KnowledgeFaq> missing = faqRepository.findEnabledByKnowledgeBaseIds(kbIds).stream()
                    .filter(f -> f.getQuestion() != null && !f.getQuestion().isBlank()
                            && f.getAnswer() != null && !f.getAnswer().isBlank())
                    .filter(f -> {
                        CachedVec c = cache.get(f.getId());
                        return c == null || !modelKey.equals(c.modelKey()) || !f.getQuestion().equals(c.question());
                    })
                    .limit(MAX_VECTOR_FAQS)
                    .toList();
            if (!missing.isEmpty()) {
                log.info("FAQ 直答：启动后预先计算 {} 个知识库的 {} 条 FAQ 问题向量", kbIds.size(), missing.size());
                warmUpAsync(missing, modelKey);
            }
        } catch (RuntimeException e) {
            log.warn("FAQ 直答预计算跳过: {}", e.getMessage());
        }
    }

    private void warmUpAsync(List<KnowledgeFaq> faqs, String modelKey) {
        if (!warming.compareAndSet(false, true)) {
            return;
        }
        List<KnowledgeFaq> copy = List.copyOf(faqs);
        warmer.submit(() -> {
            try {
                embedInto(copy, modelKey);
                log.info("FAQ 直答：已计算 {} 条 FAQ 问题向量", copy.size());
            } catch (RuntimeException e) {
                log.warn("FAQ 直答后台计算问题向量失败: {}", e.getMessage());
            } finally {
                warming.set(false);
            }
        });
    }

    private List<String> activeKnowledgeBases(List<String> ids) {
        List<String> clean = ids.stream().filter(Objects::nonNull).map(String::strip).filter(s -> !s.isEmpty()).distinct().toList();
        List<String> active = new ArrayList<>();
        for (KnowledgeBase kb : knowledgeBaseRepository.findAllById(clean)) {
            if (!Boolean.FALSE.equals(kb.getEnabled())) {
                active.add(kb.getId());
            }
        }
        return active;
    }

    private Match toMatch(KnowledgeFaq f, String method, double similarity, Double runnerUp) {
        return new Match(f, method, similarity, runnerUp,
                mediaUrls(f.getImageUrls(), KnowledgeBaseService.MAX_FAQ_IMAGES),
                mediaUrls(f.getVideoUrls(), KnowledgeBaseService.MAX_FAQ_VIDEOS));
    }

    private List<String> mediaUrls(String json, int max) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() {}).stream()
                    .filter(u -> u != null && !u.isBlank()).map(String::strip).limit(max).toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    static float[] normalize(float[] v) {
        if (v == null) {
            throw new IllegalStateException("向量模型没有返回向量");
        }
        double sum = 0;
        for (float x : v) {
            sum += x * x;
        }
        double n = Math.sqrt(sum);
        float[] out = new float[v.length];
        if (n == 0) {
            return out;
        }
        for (int i = 0; i < v.length; i++) {
            out[i] = (float) (v[i] / n);
        }
        return out;
    }

    private static double dot(float[] a, float[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) {
            s += a[i] * b[i];
        }
        return s;
    }

    private static double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    /** 默认用「模型网关 → 向量模型」里激活的模型；没有激活配置时不做向量匹配（不用哈希投影兜底，那样的相似度没有意义） */
    static Embedder activeModelEmbedder(EmbeddingConfigService service) {
        return new Embedder() {
            private EmbeddingConfig active() {
                return service == null ? null : service.getActiveConfig().orElse(null);
            }

            @Override
            public String modelKey() {
                EmbeddingConfig c = active();
                if (c == null) {
                    return null;
                }
                return c.getId() + "|" + c.getModelName() + "|" + c.getBaseUrl() + "|" + c.getDimension() + "|" + c.getUpdatedAt();
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                EmbeddingConfig c = active();
                if (c == null) {
                    throw new IllegalStateException("没有激活的向量模型");
                }
                return service.requestEmbeddings(c.getBaseUrl(), service.decryptKey(c.getApiKeyEncrypted()),
                        service.decryptHeaders(c), c.getModelName(), texts, Duration.ofSeconds(8), Duration.ofSeconds(20));
            }
        };
    }

    /** 测试用：当前缓存的 FAQ 问题向量条数 */
    int cachedCount() {
        return cache.size();
    }
}
