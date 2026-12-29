package com.shimeta.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.EmbeddingConfig;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.KnowledgeFaqAlias;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeFaqAliasRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * FAQ 优先直答：用户问题与知识库里的 FAQ 问法匹配得足够准时，直接返回 FAQ 标准答案，不调用模型。
 * <p>
 * 每条 FAQ 有一个标准问和若干已生效的相似问法（别名，v2.1.0 多问一答），统称「问法」。答案、图片和视频
 * 永远从 FAQ 本身读取。匹配顺序：
 * <ol>
 *   <li>严格精确：问法的严格键相同（去空白和普通标点，保留小数点、负号、百分号和型号连接符）。所有 FAQ 参与，
 *       包括「仅按审核问法直答」的条目。同一个键指向答案不同的 FAQ 时返回「候选冲突」，交给模型，不往下走。</li>
 *   <li>兼容精确：按旧规则（型号连接符也去掉）相同。「仅按审核问法直答」的条目不参与。</li>
 *   <li>向量：只和问法比（不含答案）。每条 FAQ 取各问法的最高分，相似度 ≥ 门槛，且明显高于答案不同的第二名
 *       （差距 ≥ margin）。同一 FAQ 的多个问法不会互相挤占第二名。</li>
 *   <li>文字：向量没命中时，用户问题的每个字都出现在某个问法里、连续两字的组合至少一半也出现，且向量相似度
 *       不太低（≥ {@value #LEXICAL_MIN_SIMILARITY}）时命中。</li>
 *   <li>向量和文字匹配都要过数字一致性检查；最接近的问法属于「仅按审核问法直答」的条目或数字对不上时，
 *       不往下顺延拿低分条目顶上，交给模型。</li>
 * </ol>
 * 问题向量按「知识库 + 模型指纹 + 问法文本」缓存在内存里，并持久化到 faq_question_vectors，重启后直接读回。
 * 没有激活向量模型、向量调用失败、问法太多时只做精确匹配。
 */
@Service
public class FaqDirectAnswerService {

    private static final Logger log = LoggerFactory.getLogger(FaqDirectAnswerService.class);
    /** 一次请求里同步补算向量的问法数上限；超出时后台补算，这次只做精确匹配 */
    static final int SYNC_EMBED_LIMIT = 64;
    /** 参与向量匹配的问法（标准问 + 已生效别名）总数上限的默认值，可用 app.faq-direct.max-vector-questions 调整 */
    static final int DEFAULT_MAX_VECTOR_QUESTIONS = 15000;
    private static final int BATCH = 32;
    /** 问题文本预处理版本：改了送进向量模型前的处理方式就加一，旧向量自动作废 */
    static final String PREPROCESS_VERSION = "p1";

    public static final String METHOD_EXACT = "exact";
    public static final String METHOD_VECTOR = "vector";
    public static final String METHOD_LEXICAL = "lexical";

    /** 文字匹配命中时向量相似度的下限，挡住字面相近但意思无关的问题 */
    static final double LEXICAL_MIN_SIMILARITY = 0.75;
    /** 文字匹配要求用户问题里连续两字的组合至少有这么多出现在 FAQ 问法里 */
    static final double LEXICAL_MIN_BIGRAM = 0.5;
    /** 规范化后少于这么多字的问题不做文字匹配（「迪奥」这种只有名称的问法交给模型） */
    static final int LEXICAL_MIN_CHARS = 3;

    static final String NOT_RUN = "未执行";

    /** 向量接口：modelKey 为 null 表示没有可用的向量模型 */
    public interface Embedder {
        String modelKey();

        List<float[]> embed(List<String> texts);
    }

    /** 问题向量的持久化；没有时只存在内存里 */
    public interface VectorStore {
        Map<String, float[]> load(String knowledgeBaseId, String modelFp);

        void save(String knowledgeBaseId, String modelFp, Map<String, float[]> vectors);

        int prune(String knowledgeBaseId, Set<String> liveIds);
    }

    /** 命中结果；matchedQuestion 是实际命中的问法（标准问或别名） */
    public record Match(KnowledgeFaq faq, String method, double similarity, Double runnerUp,
                        List<String> images, List<String> videos, String matchedQuestion) {
        public Match(KnowledgeFaq faq, String method, double similarity, Double runnerUp,
                     List<String> images, List<String> videos) {
            this(faq, method, similarity, runnerUp, images, videos, faq == null ? null : faq.getQuestion());
        }

        public boolean viaAlias() {
            return faq != null && matchedQuestion != null && !matchedQuestion.equals(faq.getQuestion());
        }
    }

    /**
     * 匹配结果：match 为空表示未命中，reason 说明原因，topSimilarity / topQuestion 便于调门槛。
     * technical 为 true 表示没能完整匹配（没有向量模型、向量调用失败、首次计算中、问法太多、知识库不可用），
     * 这时即使设置了「没命中固定回答」也交给模型，避免本来能命中的问题被固定回答挡掉。
     * diagnostics 是给调试链路和「仅测试直答」看的各阶段结果，没跑的阶段写「未执行」。
     */
    public record Outcome(Match match, String reason, Double topSimilarity, String topQuestion, int faqCount,
                          boolean technical, Map<String, Object> diagnostics) {
        public Outcome(Match match, String reason, Double topSimilarity, String topQuestion, int faqCount) {
            this(match, reason, topSimilarity, topQuestion, faqCount, false, Map.of());
        }

        public Outcome(Match match, String reason, Double topSimilarity, String topQuestion, int faqCount,
                       boolean technical) {
            this(match, reason, topSimilarity, topQuestion, faqCount, technical, Map.of());
        }

        public boolean hit() {
            return match != null;
        }
    }

    /** 一个问法：标准问（alias=false）或已生效的相似问法 */
    record Variant(KnowledgeFaq faq, String text, boolean alias) {
    }

    private record Keys(String strict, String loose, String lexical) {
    }

    private final KnowledgeFaqRepository faqRepository;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final Embedder embedder;
    private KnowledgeFaqAliasRepository aliasRepository;
    private VectorStore vectorStore;
    private final ObjectMapper objectMapper = new ObjectMapper();
    /** 向量 id → 归一化后的问题向量 */
    private final Map<String, float[]> cache = new ConcurrentHashMap<>();
    /** 已从持久化读回过的「知识库|模型指纹」 */
    private final Set<String> loaded = ConcurrentHashMap.newKeySet();
    private volatile String currentFp;
    /** 问法文本 → 三种规范化键，避免每次请求对上万个问法重跑正则 */
    private final Map<String, Keys> keyCache = new ConcurrentHashMap<>();
    private static final int KEY_CACHE_MAX = 60000;
    private final AtomicBoolean warming = new AtomicBoolean(false);
    private volatile int warmingTotal;
    private final ExecutorService warmer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "faq-direct-warmup");
        t.setDaemon(true);
        return t;
    });

    @Value("${app.faq-direct.margin:0.05}")
    private double margin = 0.05;

    @Value("${app.faq-direct.max-vector-questions:" + DEFAULT_MAX_VECTOR_QUESTIONS + "}")
    private int maxVectorQuestions = DEFAULT_MAX_VECTOR_QUESTIONS;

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

    @Autowired(required = false)
    public void setAliasRepository(KnowledgeFaqAliasRepository aliasRepository) {
        this.aliasRepository = aliasRepository;
    }

    @Autowired(required = false)
    public void setVectorStore(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }

    void setMargin(double margin) {
        this.margin = margin;
    }

    void setMaxVectorQuestions(int max) {
        this.maxVectorQuestions = max;
    }

    public int maxVectorQuestions() {
        return maxVectorQuestions;
    }

    // ==================== 规范化 ====================

    /**
     * 兼容精确匹配用的规范化：在导入查重规则之上再去掉标点和符号，「三丽鸥在哪？」与「三丽鸥 在哪」视为相同。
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

    /**
     * 严格键：在 {@link #directKey} 基础上再保留型号连接符（字母数字之间的「-」），「B1-L105」与「B1L105」不同。
     * 只用于比较和冲突检查，不改写原始输入。别名的唯一性也按它判断。
     */
    public static String strictKey(String question) {
        String k = FaqImportService.questionKey(question);
        k = k.replaceAll("(?<=\\d)\\.(?=\\d)", "\uE000")
                .replaceAll("(?<=[a-z0-9])-(?=[a-z0-9])", "\uE003")
                .replaceAll("(?<![\\p{L}\\p{N}])-(?=\\d)", "\uE001")
                .replace("%", "\uE002");
        k = k.replaceAll("[\\p{P}\\p{S}\\s]+", "");
        return k.replace('\uE000', '.').replace('\uE001', '-').replace('\uE002', '%').replace('\uE003', '-');
    }

    private Keys keys(String text) {
        Keys k = keyCache.get(text);
        if (k == null) {
            if (keyCache.size() > KEY_CACHE_MAX) {
                keyCache.clear();
            }
            k = new Keys(strictKey(text), directKey(text), lexicalKey(text));
            keyCache.put(text, k);
        }
        return k;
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
     * 数字一致性：用户问题和候选问法都带数字且数字不一样时不能直答（「消费10元」不能答「消费1元」的条目）。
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

    // ==================== 匹配 ====================

    public Outcome match(List<String> knowledgeBaseIds, String message, double threshold) {
        Map<String, Object> diag = new LinkedHashMap<>();
        diag.put("exact", NOT_RUN);
        diag.put("vector", NOT_RUN);
        diag.put("lexical", NOT_RUN);
        if (message == null || message.isBlank() || knowledgeBaseIds == null || knowledgeBaseIds.isEmpty()) {
            return new Outcome(null, "没有问题或没有知识库", null, null, 0, false, diag);
        }
        List<String> kbIds = activeKnowledgeBases(knowledgeBaseIds);
        if (kbIds.isEmpty()) {
            return new Outcome(null, "知识库不可用", null, null, 0, true, diag);
        }
        List<KnowledgeFaq> faqs = enabledFaqs(kbIds);
        if (faqs.isEmpty()) {
            return new Outcome(null, "知识库里没有启用的 FAQ", null, null, 0, false, diag);
        }
        List<Variant> variants = variants(faqs, kbIds);
        diag.put("questionCount", variants.size());
        diag.put("aliasCount", variants.stream().filter(Variant::alias).count());

        Outcome exact = exactStage(variants, message, faqs.size(), diag, true);
        if (exact == null) {
            exact = exactStage(variants, message, faqs.size(), diag, false);
        }
        if (exact != null) {
            return exact;
        }
        diag.put("exact", "未命中");

        if (variants.size() > maxVectorQuestions) {
            String r = "问法共 " + variants.size() + " 条，超过向量匹配上限 " + maxVectorQuestions + "，只做精确匹配";
            diag.put("vector", r);
            diag.put("vectorStatus", "超过上限");
            return new Outcome(null, r, null, null, faqs.size(), true, diag);
        }
        String modelKey;
        try {
            modelKey = embedder.modelKey();
        } catch (RuntimeException e) {
            modelKey = null;
        }
        if (modelKey == null) {
            diag.put("vector", "没有激活的向量模型");
            diag.put("vectorStatus", "没有向量模型");
            return new Outcome(null, "没有激活的向量模型，只做精确匹配", null, null, faqs.size(), true, diag);
        }
        String fp = fingerprint(modelKey);
        try {
            prepareCache(kbIds, fp);
            List<Variant> missing = missing(variants, fp);
            if (missing.size() > SYNC_EMBED_LIMIT) {
                warmUpAsync(missing, fp, null);
                String r = "首次使用，正在后台计算 " + missing.size() + " 条 FAQ 问题向量，这次只做精确匹配";
                diag.put("vector", r);
                diag.put("vectorStatus", "计算中");
                return new Outcome(null, r, null, null, faqs.size(), true, diag);
            }
            embedInto(missing, fp);
            diag.put("vectorStatus", "就绪");
            float[] q = normalize(embedder.embed(List.of(message.strip())).get(0));
            return rank(variants, q, fp, threshold, message, faqs.size(), diag);
        } catch (RuntimeException e) {
            log.warn("FAQ 直答向量匹配失败，改走正常流程: {}", e.getMessage());
            diag.put("vector", "向量匹配失败：" + e.getMessage());
            diag.put("vectorStatus", "失败");
            return new Outcome(null, "向量匹配失败：" + e.getMessage(), null, null, faqs.size(), true, diag);
        }
    }

    /** 日志纠错推荐：和问题最接近的几条 FAQ（每条 FAQ 只出现一次，按它最接近的问法打分） */
    public record Suggestion(KnowledgeFaq faq, double score, String matchedQuestion) {
    }

    /**
     * 按向量相似度推荐 FAQ，不判断门槛、数字和冲突（只给人工挑选用）。没有向量模型、向量还没算好
     * （缺的超过同步计算上限）或出错时返回空列表，调用方改用关键词搜索。
     */
    public List<Suggestion> suggest(List<String> knowledgeBaseIds, String message, int limit) {
        if (message == null || message.isBlank() || knowledgeBaseIds == null || knowledgeBaseIds.isEmpty() || limit <= 0) {
            return List.of();
        }
        try {
            List<String> kbIds = activeKnowledgeBases(knowledgeBaseIds);
            if (kbIds.isEmpty()) {
                return List.of();
            }
            List<KnowledgeFaq> faqs = enabledFaqs(kbIds);
            if (faqs.isEmpty()) {
                return List.of();
            }
            List<Variant> variants = variants(faqs, kbIds);
            if (variants.size() > maxVectorQuestions) {
                return List.of();
            }
            String modelKey = embedder.modelKey();
            if (modelKey == null) {
                return List.of();
            }
            String fp = fingerprint(modelKey);
            prepareCache(kbIds, fp);
            List<Variant> missing = missing(variants, fp);
            if (missing.size() > SYNC_EMBED_LIMIT) {
                warmUpAsync(missing, fp, null);
                return List.of();
            }
            embedInto(missing, fp);
            float[] q = normalize(embedder.embed(List.of(message.strip())).get(0));
            List<Suggestion> out = new ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (Scored s : scoreAll(variants, q, fp)) {
                if (seen.add(s.faq().getId())) {
                    out.add(new Suggestion(s.faq(), round(s.score()), s.v().text()));
                    if (out.size() >= limit) {
                        break;
                    }
                }
            }
            return out;
        } catch (RuntimeException e) {
            log.warn("FAQ 推荐失败: {}", e.getMessage());
            return List.of();
        }
    }

    private List<KnowledgeFaq> enabledFaqs(List<String> kbIds) {
        return faqRepository.findEnabledByKnowledgeBaseIds(kbIds).stream()
                .filter(f -> f.getQuestion() != null && !f.getQuestion().isBlank()
                        && f.getAnswer() != null && !f.getAnswer().isBlank())
                .toList();
    }

    /** 标准问在前（按 FAQ 创建时间），已生效别名在后；别名只挂在启用、答案非空的 FAQ 上 */
    List<Variant> variants(List<KnowledgeFaq> faqs, List<String> kbIds) {
        List<Variant> out = new ArrayList<>(faqs.size());
        Map<String, KnowledgeFaq> byId = new HashMap<>();
        for (KnowledgeFaq f : faqs) {
            out.add(new Variant(f, f.getQuestion().strip(), false));
            byId.put(f.getId(), f);
        }
        if (aliasRepository != null) {
            for (KnowledgeFaqAlias a : aliasRepository.findActiveByKnowledgeBaseIds(kbIds)) {
                KnowledgeFaq f = byId.get(a.getFaqId());
                if (f != null && a.getQuestion() != null && !a.getQuestion().isBlank()) {
                    out.add(new Variant(f, a.getQuestion().strip(), true));
                }
            }
        }
        return out;
    }

    /** 精确匹配，没命中返回 null；同一个键指向答案不同的 FAQ 时返回「候选冲突」 */
    private Outcome exactStage(List<Variant> variants, String message, int faqCount, Map<String, Object> diag,
                               boolean strict) {
        String key = strict ? strictKey(message) : directKey(message);
        if (key.isEmpty()) {
            return null;
        }
        List<Variant> hits = new ArrayList<>();
        for (Variant v : variants) {
            if (!strict && v.faq().strictOnly()) {
                continue;
            }
            Keys k = keys(v.text());
            if (key.equals(strict ? k.strict() : k.loose())) {
                hits.add(v);
            }
        }
        if (hits.isEmpty()) {
            return null;
        }
        Variant first = hits.get(0);
        for (Variant other : hits) {
            if (!sameAnswer(first.faq(), other.faq())) {
                String r = "问法同时对应「" + first.faq().getQuestion() + "」和「" + other.faq().getQuestion()
                        + "」两条答案不同的 FAQ（候选冲突），交给模型";
                diag.put("exact", "候选冲突");
                diag.put("conflict", List.of(first.faq().getId(), other.faq().getId()));
                return new Outcome(null, r, 1.0, first.faq().getQuestion(), faqCount, false, diag);
            }
        }
        diag.put("exact", strict ? "命中（严格）" : "命中（兼容）");
        diag.put("matchedQuestion", first.text());
        String reason = first.alias() ? "与相似问法「" + first.text() + "」相同" : "问题相同";
        return new Outcome(toMatch(first.faq(), METHOD_EXACT, 1.0, null, first.text()), reason, 1.0,
                first.faq().getQuestion(), faqCount, false, diag);
    }

    private record Scored(Variant v, double score) {
        KnowledgeFaq faq() {
            return v.faq();
        }
    }

    private Outcome rank(List<Variant> variants, float[] q, String fp, double threshold, String message,
                         int faqCount, Map<String, Object> diag) {
        List<Scored> scored = scoreAll(variants, q, fp);
        Outcome vector = rankByVector(scored, threshold, message, faqCount, diag);
        if (vector.hit() || vector.technical() || Boolean.TRUE.equals(diag.get("protectedTop"))) {
            return vector;
        }
        Outcome lexical = rankByText(scored, message, faqCount, diag);
        return lexical != null ? lexical : vector;
    }

    private List<Scored> scoreAll(List<Variant> variants, float[] q, String fp) {
        List<Scored> scored = new ArrayList<>(variants.size());
        for (Variant v : variants) {
            float[] c = cache.get(vectorId(v, fp));
            if (c == null || c.length != q.length) {
                continue;
            }
            scored.add(new Scored(v, dot(q, c)));
        }
        scored.sort((a, b) -> Double.compare(b.score(), a.score()));
        return scored;
    }

    private Outcome rankByVector(List<Scored> scored, double threshold, String message, int faqCount,
                                 Map<String, Object> diag) {
        if (scored.isEmpty()) {
            diag.put("vector", "没有可比较的 FAQ 向量");
            return new Outcome(null, "没有可比较的 FAQ 向量", null, null, faqCount, true, diag);
        }
        Scored best = scored.get(0);
        // 第二名：答案与第一名不同的最高分（同一 FAQ 的其他问法、重复录入且答案相同的 FAQ 不算竞争）
        Scored second = null;
        for (int i = 1; i < scored.size(); i++) {
            if (!sameAnswer(best.faq(), scored.get(i).faq())) {
                second = scored.get(i);
                break;
            }
        }
        double top = round(best.score());
        Double runnerUp = second == null ? null : round(second.score());
        diag.put("candidates", candidates(best, second));
        diag.put("threshold", threshold);
        diag.put("margin", margin);
        if (runnerUp != null) {
            diag.put("gap", round(best.score() - second.score()));
        }
        String standard = best.faq().getQuestion();
        if (best.score() < threshold) {
            String r = "最高相似度 " + top + " 低于门槛 " + threshold;
            diag.put("vector", r);
            return new Outcome(null, r, top, standard, faqCount, false, diag);
        }
        if (best.faq().strictOnly()) {
            String r = "最接近的「" + standard + "」只按审核问法直答，交给模型";
            diag.put("vector", r);
            diag.put("protectedTop", true);
            return new Outcome(null, r, top, standard, faqCount, false, diag);
        }
        // 第一名数字对不上时不往下顺延，交给模型（不能拿低分的条目顶上）
        if (!numbersConsistent(message, best.v().text())) {
            String r = "问题里的数字和「" + best.v().text() + "」不一致，交给模型";
            diag.put("vector", r);
            return new Outcome(null, r, top, standard, faqCount, false, diag);
        }
        if (second != null && best.score() - second.score() < margin) {
            String r = "第一名 " + top + " 与第二名 " + runnerUp + " 太接近（「" + second.faq().getQuestion() + "」），交给模型";
            diag.put("vector", r);
            return new Outcome(null, r, top, standard, faqCount, false, diag);
        }
        diag.put("vector", "命中");
        diag.put("matchedQuestion", best.v().text());
        String reason = best.v().alias() ? "相似度 " + top + "（相似问法「" + best.v().text() + "」）" : "相似度 " + top;
        return new Outcome(toMatch(best.faq(), METHOD_VECTOR, top, runnerUp, best.v().text()), reason, top, standard,
                faqCount, false, diag);
    }

    private static List<Map<String, Object>> candidates(Scored best, Scored second) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Scored s : new Scored[]{best, second}) {
            if (s == null) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("faqId", s.faq().getId());
            m.put("standardQuestion", s.faq().getQuestion());
            m.put("matchedQuestion", s.v().text());
            m.put("alias", s.v().alias());
            m.put("similarity", round(s.score()));
            if (s.faq().strictOnly()) {
                m.put("strictOnly", true);
            }
            out.add(m);
        }
        return out;
    }

    /** 文字匹配，没有符合条件的问法时返回 null */
    private Outcome rankByText(List<Scored> scored, String message, int faqCount, Map<String, Object> diag) {
        String qk = lexicalKey(message);
        if (qk.codePointCount(0, qk.length()) < LEXICAL_MIN_CHARS) {
            diag.put("lexical", "问题太短，不做文字匹配");
            return null;
        }
        record Cand(Scored s, double bigrams) {
        }
        // 每条 FAQ 只留最好的一个问法
        Map<String, Cand> perFaq = new LinkedHashMap<>();
        for (Scored s : scored) {
            if (s.score() < LEXICAL_MIN_SIMILARITY) {
                break;
            }
            double[] cov = coverage(qk, keys(s.v().text()).lexical());
            if (cov[0] >= 1.0 && cov[1] >= LEXICAL_MIN_BIGRAM && numbersConsistent(message, s.v().text())) {
                Cand c = new Cand(s, cov[1]);
                perFaq.merge(s.faq().getId(), c, (a, b) -> a.bigrams() != b.bigrams()
                        ? (a.bigrams() > b.bigrams() ? a : b) : (a.s().score() >= b.s().score() ? a : b));
            }
        }
        if (perFaq.isEmpty()) {
            diag.put("lexical", "没有字面足够接近的问法");
            return null;
        }
        List<Cand> cands = new ArrayList<>(perFaq.values());
        cands.sort((a, b) -> a.bigrams() != b.bigrams() ? Double.compare(b.bigrams(), a.bigrams())
                : Double.compare(b.s().score(), a.s().score()));
        Cand best = cands.get(0);
        Cand rival = null;
        for (int i = 1; i < cands.size(); i++) {
            if (!sameAnswer(best.s().faq(), cands.get(i).s().faq())) {
                rival = cands.get(i);
                break;
            }
        }
        double top = round(best.s().score());
        String standard = best.s().faq().getQuestion();
        if (best.s().faq().strictOnly()) {
            String r = "文字最接近的「" + standard + "」只按审核问法直答，交给模型";
            diag.put("lexical", r);
            return new Outcome(null, r, top, standard, faqCount, false, diag);
        }
        if (rival != null && rival.bigrams() == best.bigrams() && best.s().score() - rival.s().score() < margin) {
            String r = "文字匹配有两条接近（「" + standard + "」「" + rival.s().faq().getQuestion() + "」），交给模型";
            diag.put("lexical", r);
            return new Outcome(null, r, top, standard, faqCount, false, diag);
        }
        Double runnerUp = rival == null ? null : round(rival.s().score());
        diag.put("lexical", "命中");
        diag.put("matchedQuestion", best.s().v().text());
        return new Outcome(toMatch(best.s().faq(), METHOD_LEXICAL, top, runnerUp, best.s().v().text()),
                "文字匹配，相似度 " + top, top, standard, faqCount, false, diag);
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
     * 并统一「哪里 / 哪儿 / 什么地方」等说法。用户问题和 FAQ 问法按同一规则处理。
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

    /** 返回 {用户问题的字在 FAQ 问法里出现的比例, 用户问题连续两字组合在 FAQ 问法里出现的比例} */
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

    /** 答案相同：正文相同且图片、视频也相同（相同正文但媒体不同视为不同回答） */
    private boolean sameAnswer(KnowledgeFaq a, KnowledgeFaq b) {
        if (a == null || b == null) {
            return false;
        }
        if (Objects.equals(a.getId(), b.getId())) {
            return true;
        }
        return Objects.equals(a.getAnswer().strip(), b.getAnswer().strip())
                && mediaUrls(a.getImageUrls(), Integer.MAX_VALUE).equals(mediaUrls(b.getImageUrls(), Integer.MAX_VALUE))
                && mediaUrls(a.getVideoUrls(), Integer.MAX_VALUE).equals(mediaUrls(b.getVideoUrls(), Integer.MAX_VALUE));
    }

    // ==================== 问题向量 ====================

    /** 模型指纹：模型配置 ID、去敏端点、模型名、维度和预处理版本的摘要；轮换密钥不会改变它 */
    static String fingerprint(String modelKey) {
        return FaqQuestionVectorStore.sha256(modelKey + "|" + PREPROCESS_VERSION);
    }

    private static String vectorId(Variant v, String fp) {
        return FaqQuestionVectorStore.vectorId(v.faq().getKnowledgeBaseId(), fp, v.text());
    }

    /** 换了模型时清空内存；每个知识库在当前模型下第一次用到时从持久化读回 */
    private void prepareCache(Collection<String> kbIds, String fp) {
        if (!fp.equals(currentFp)) {
            synchronized (this) {
                if (!fp.equals(currentFp)) {
                    cache.clear();
                    loaded.clear();
                    currentFp = fp;
                }
            }
        }
        if (vectorStore == null) {
            return;
        }
        for (String kb : kbIds) {
            if (loaded.add(kb + "|" + fp)) {
                try {
                    Map<String, float[]> got = vectorStore.load(kb, fp);
                    cache.putAll(got);
                    if (!got.isEmpty()) {
                        log.info("FAQ 直答：从数据库读回知识库 {} 的 {} 条问题向量", kb, got.size());
                    }
                } catch (RuntimeException e) {
                    loaded.remove(kb + "|" + fp);
                    log.warn("FAQ 直答读回问题向量失败，改为按需计算: {}", e.getMessage());
                }
            }
        }
    }

    /** 还没有向量的问法，同一知识库里相同文本只算一次 */
    private List<Variant> missing(List<Variant> variants, String fp) {
        List<Variant> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Variant v : variants) {
            String id = vectorId(v, fp);
            if (!cache.containsKey(id) && seen.add(id)) {
                out.add(v);
            }
        }
        return out;
    }

    private void embedInto(List<Variant> variants, String fp) {
        for (int i = 0; i < variants.size(); i += BATCH) {
            List<Variant> part = variants.subList(i, Math.min(variants.size(), i + BATCH));
            List<float[]> vectors = embedder.embed(part.stream().map(Variant::text).toList());
            if (vectors == null || vectors.size() != part.size()) {
                throw new IllegalStateException("向量模型返回的条数与请求不一致");
            }
            Map<String, Map<String, float[]>> byKb = new LinkedHashMap<>();
            for (int j = 0; j < part.size(); j++) {
                Variant v = part.get(j);
                float[] vec = normalize(vectors.get(j));
                String id = vectorId(v, fp);
                cache.put(id, vec);
                byKb.computeIfAbsent(v.faq().getKnowledgeBaseId(), k -> new LinkedHashMap<>()).put(id, vec);
            }
            persist(byKb, fp);
        }
    }

    private void persist(Map<String, Map<String, float[]>> byKb, String fp) {
        if (vectorStore == null) {
            return;
        }
        try {
            byKb.forEach((kb, vecs) -> vectorStore.save(kb, fp, vecs));
        } catch (RuntimeException e) {
            // 写库失败不影响这次匹配，内存里已经有了；下次重启会重新计算
            log.warn("FAQ 直答保存问题向量失败: {}", e.getMessage());
        }
    }

    /**
     * 后台预先计算这些知识库的 FAQ 问题向量（服务启动、改了问法之后），并清理不再使用的旧向量。
     * 已持久化的向量直接读回，不再向模型提交。没有向量模型或出错时只记日志，提问时照常按需补算。
     */
    public void prewarm(Collection<String> knowledgeBaseIds) {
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
            String fp = fingerprint(modelKey);
            prepareCache(kbIds, fp);
            List<Variant> variants = variants(enabledFaqs(kbIds), kbIds);
            if (variants.size() > maxVectorQuestions) {
                log.warn("FAQ 直答：{} 个知识库的问法共 {} 条，超过向量匹配上限 {}，只做精确匹配",
                        kbIds.size(), variants.size(), maxVectorQuestions);
                return;
            }
            Map<String, Set<String>> live = new LinkedHashMap<>();
            for (String kb : kbIds) {
                live.put(kb, new HashSet<>());
            }
            for (Variant v : variants) {
                live.computeIfAbsent(v.faq().getKnowledgeBaseId(), k -> new HashSet<>()).add(vectorId(v, fp));
            }
            List<Variant> missing = missing(variants, fp);
            if (missing.isEmpty()) {
                pruneStale(live);
                return;
            }
            log.info("FAQ 直答：预先计算 {} 个知识库的 {} 条 FAQ 问题向量（已有 {} 条）",
                    kbIds.size(), missing.size(), variants.size() - missing.size());
            warmUpAsync(missing, fp, live);
        } catch (RuntimeException e) {
            log.warn("FAQ 直答预计算跳过: {}", e.getMessage());
        }
    }

    private void pruneStale(Map<String, Set<String>> live) {
        if (vectorStore == null || live == null) {
            return;
        }
        try {
            live.forEach(vectorStore::prune);
        } catch (RuntimeException e) {
            log.warn("FAQ 直答清理旧问题向量失败: {}", e.getMessage());
        }
    }

    private void warmUpAsync(List<Variant> variants, String fp, Map<String, Set<String>> live) {
        if (!warming.compareAndSet(false, true)) {
            return;
        }
        List<Variant> copy = List.copyOf(variants);
        warmingTotal = copy.size();
        warmer.submit(() -> {
            try {
                embedInto(copy, fp);
                log.info("FAQ 直答：已计算 {} 条 FAQ 问题向量", copy.size());
                pruneStale(live);
            } catch (RuntimeException e) {
                log.warn("FAQ 直答后台计算问题向量失败: {}", e.getMessage());
            } finally {
                warmingTotal = 0;
                warming.set(false);
            }
        });
    }

    /** 某个知识库的直答问题向量进度，给知识库页面和诊断显示 */
    public Map<String, Object> vectorStatus(String knowledgeBaseId) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> kbIds = List.of(knowledgeBaseId);
        List<Variant> variants = variants(enabledFaqs(kbIds), kbIds);
        out.put("questionCount", variants.size());
        out.put("aliasCount", variants.stream().filter(Variant::alias).count());
        out.put("maxVectorQuestions", maxVectorQuestions);
        out.put("overLimit", variants.size() > maxVectorQuestions);
        String modelKey;
        try {
            modelKey = embedder.modelKey();
        } catch (RuntimeException e) {
            modelKey = null;
        }
        out.put("modelReady", modelKey != null);
        if (modelKey != null) {
            String fp = fingerprint(modelKey);
            prepareCache(kbIds, fp);
            out.put("vectorReady", variants.size() - missing(variants, fp).size());
        } else {
            out.put("vectorReady", 0);
        }
        out.put("warming", warming.get());
        return out;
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

    private Match toMatch(KnowledgeFaq f, String method, double similarity, Double runnerUp, String matchedQuestion) {
        return new Match(f, method, similarity, runnerUp,
                mediaUrls(f.getImageUrls(), KnowledgeBaseService.MAX_FAQ_IMAGES),
                mediaUrls(f.getVideoUrls(), KnowledgeBaseService.MAX_FAQ_VIDEOS), matchedQuestion);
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

    /** 端点去掉账号、查询串，只留协议、主机、端口和路径，避免把密钥带进指纹 */
    static String safeEndpoint(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "";
        }
        try {
            URI u = URI.create(baseUrl.strip());
            return (u.getScheme() == null ? "" : u.getScheme() + "://") + (u.getHost() == null ? "" : u.getHost())
                    + (u.getPort() > 0 ? ":" + u.getPort() : "") + (u.getPath() == null ? "" : u.getPath().replaceAll("/+$", ""));
        } catch (IllegalArgumentException e) {
            return baseUrl.replaceAll("[?#].*$", "");
        }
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
                // 不含 updatedAt：轮换密钥、改超时不应让上万条问题向量全部重算
                return c.getId() + "|" + c.getModelName() + "|" + safeEndpoint(c.getBaseUrl()) + "|" + c.getDimension();
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                EmbeddingConfig c = active();
                if (c == null) {
                    throw new IllegalStateException("没有激活的向量模型");
                }
                // 单条问题：和工具选择、检索共用本次请求的向量（预计算的批量问法不走这里）
                String reuseKey = com.shimeta.service.tool.RequestVectorCache.modelKey(c);
                if (texts.size() == 1) {
                    float[] hit = com.shimeta.service.tool.RequestVectorCache.get(reuseKey, texts.get(0));
                    if (hit != null) {
                        return List.of(hit.clone());
                    }
                }
                List<float[]> out = service.requestEmbeddings(c.getBaseUrl(), service.decryptKey(c.getApiKeyEncrypted()),
                        service.decryptHeaders(c), c.getModelName(), texts, Duration.ofSeconds(8), Duration.ofSeconds(20));
                if (texts.size() == 1 && out != null && out.size() == 1) {
                    com.shimeta.service.tool.RequestVectorCache.put(reuseKey, texts.get(0), out.get(0).clone());
                }
                return out;
            }
        };
    }

    /** 测试用：当前缓存的问题向量条数 */
    int cachedCount() {
        return cache.size();
    }
}
