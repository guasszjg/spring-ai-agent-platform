package com.shimeta.service.tool;

import com.shimeta.model.EmbeddingConfig;
import com.shimeta.service.EmbeddingConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * 动态工具加载：智能加载（AUTO）时，用当前激活的文本向量模型比较问题和每个工具的用途、示例，
 * 再和「不需要工具」的说法比，只把明显相关的工具发给模型，允许一个都不带。
 * <ul>
 *   <li>不调用大模型，不维护业务关键词；分数是余弦相似度，不是概率，阈值按向量模型校准；</li>
 *   <li>只用真实向量：没有激活的向量模型、超时或出错时不用哈希投影凑数，按设置回退（默认不带可选工具）；</li>
 *   <li>复合问题按逗号、「并」「然后」等拆成几句分别打分，取每个工具最好的一句；以「不、别、不用」开头的那句不参与；</li>
 *   <li>问题向量先查本次请求的复用缓存（FAQ 直答、检索算过的不再算）；工具画像向量按「模型 + 文本」缓存，
 *       后台预计算，一次请求最多一次向量请求，缺的画像太多时只同步补一部分，其余交给后台；</li>
 *   <li>只决定发不发定义，不触发任何工具执行。</li>
 * </ul>
 */
@Service
public class ToolRoutingService {

    private static final Logger log = LoggerFactory.getLogger(ToolRoutingService.class);

    /** 向量接口：modelKey 为 null 表示没有可用的真实向量模型 */
    public interface Vectors {
        String modelKey();

        List<float[]> embed(List<String> texts, int timeoutMs);
    }

    /**
     * 平台通用的「不需要工具」对照说法：寒暄、普通咨询、规则和推荐类问题。不含任何行业或品牌词，
     * 智能体可以在设置里补充自己的（如本业务常见的咨询问法）。
     */
    static final List<String> PLATFORM_NO_TOOL = List.of(
            "你好", "谢谢你", "你是谁", "介绍一下你们", "有什么推荐的吗", "有哪些可以选择的", "这个多少钱",
            "收费标准是什么", "营业时间是几点到几点", "有什么优惠活动", "规则是怎样的", "怎么办理", "这是什么意思",
            "可以退换吗", "有没有这项服务", "帮我解释一下", "好的知道了", "再见");

    /**
     * 第二名与第一名分差在这个范围内、也过了门槛时一起加载。校准时 0 最好（相近的步骤类工具常常互斥，
     * 比如「选第几个」和「下一步」），所以只有并列才一起带；互补的工具用「依赖」配置成组。
     */
    static final double CLOSE_GAP = 0.0;
    static final double PURPOSE_WEIGHT = 0.4;
    /** 一次请求里同步补算的工具画像文本最多几条，其余后台算 */
    static final int MAX_SYNC_TEXTS = 64;
    static final int WARM_BATCH = 32;
    static final int CACHE_LIMIT = 8000;
    static final int MAX_CLAUSES = 4;

    /** 拆句：标点和常见连接词（语言规则，不含业务词） */
    private static final Pattern SPLIT = Pattern.compile("(?:，|,|。|；|;|！|!|？|\\?|并且|然后|并|再)");
    /** 否定开头的分句不参与打分（「不用带路，告诉我几家火锅店」） */
    private static final Pattern NEGATED = Pattern.compile("^(?:我)?(?:不|别|无需|不用|不要|没有|不想)");

    private final Vectors vectors;
    private final Map<String, float[]> cache = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
                    return size() > CACHE_LIMIT;
                }
            });
    /** 正在后台算的文本（合并重复的预计算） */
    private final Set<String> warming = ConcurrentHashMap.newKeySet();
    private final ExecutorService warmer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tool-profile-warm");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public ToolRoutingService(@Autowired(required = false) EmbeddingConfigService embeddingConfigService) {
        this(activeModel(embeddingConfigService));
    }

    public ToolRoutingService(Vectors vectors) {
        this.vectors = vectors;
    }

    /** 当前激活的文本向量模型（和 FAQ 直答、知识库检索用同一个）；没有激活配置时不做语义选择 */
    static Vectors activeModel(EmbeddingConfigService service) {
        return new Vectors() {
            private EmbeddingConfig active() {
                return service == null ? null : service.getActiveConfig().orElse(null);
            }

            @Override
            public String modelKey() {
                return RequestVectorCache.modelKey(active());
            }

            @Override
            public List<float[]> embed(List<String> texts, int timeoutMs) {
                EmbeddingConfig c = active();
                if (c == null) {
                    throw new IllegalStateException("没有激活的向量模型");
                }
                Duration t = Duration.ofMillis(Math.max(300, timeoutMs));
                return service.requestEmbeddings(c.getBaseUrl(), service.decryptKey(c.getApiKeyEncrypted()),
                        service.decryptHeaders(c), c.getModelName(), texts, t, t);
            }
        };
    }

    public ToolLoadPlan plan(String query, List<Map<String, Object>> candidates, Collection<String> systemNames,
                             ToolLoadingConfig config, Set<String> sessionCalled) {
        return plan(query, candidates, systemNames, config, sessionCalled, List.of());
    }

    /**
     * @param query         用户问题
     * @param candidates    本轮可用的工具定义（已按授权、平台可用、智能体勾选、通道能力过滤）
     * @param systemNames   系统必需的工具（load_skill、search_knowledge），始终保留
     * @param config        工具加载设置
     * @param sessionCalled 本会话近期调用过的工具（用于「先有结果才可用」的工具）
     * @param unavailable   智能体勾选了、但本轮不可用的工具（平台停用、已删除、缺少必需绑定），只用于说明原因
     */
    public ToolLoadPlan plan(String query, List<Map<String, Object>> candidates, Collection<String> systemNames,
                             ToolLoadingConfig config, Set<String> sessionCalled, Collection<String> unavailable) {
        long start = System.currentTimeMillis();
        List<Map<String, Object>> defs = candidates == null ? List.of() : candidates;
        Set<String> system = systemNames == null ? Set.of() : new LinkedHashSet<>(systemNames);
        if (config == null || !config.auto()) {
            List<ToolLoadPlan.Entry> all = new ArrayList<>();
            for (Map<String, Object> t : defs) {
                String n = ToolLoadPlan.nameOf(t);
                all.add(new ToolLoadPlan.Entry(n, system.contains(n) ? ToolLoadPlan.Kind.SYSTEM : ToolLoadPlan.Kind.ALL,
                        null, null, null));
            }
            return new ToolLoadPlan(ToolLoadingConfig.ALL, defs, all, List.of(), null, null, defs.size(), 0, 0, 0,
                    List.of(), 0, List.of());
        }
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        for (Map<String, Object> t : defs) {
            String n = ToolLoadPlan.nameOf(t);
            if (n != null) {
                byName.putIfAbsent(n, t);
            }
        }
        List<ToolLoadPlan.Entry> loaded = new ArrayList<>();
        List<ToolLoadPlan.Entry> skipped = new ArrayList<>();
        if (unavailable != null) {
            for (String n : new LinkedHashSet<>(unavailable)) {
                if (!byName.containsKey(n)) {
                    skipped.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC,
                            "已勾选，但本轮不可用（平台停用、已删除或缺少必需的参数绑定）", null, null));
                }
            }
        }
        Set<String> pinned = new LinkedHashSet<>(config.pinned());
        for (String p : pinned) {
            if (!byName.containsKey(p) && skipped.stream().noneMatch(e -> e.name().equals(p))) {
                skipped.add(new ToolLoadPlan.Entry(p, ToolLoadPlan.Kind.PINNED, "始终加载，但本轮不可用或没有启用", null, null));
            }
        }
        List<String> optional = new ArrayList<>();
        Set<String> gated = new LinkedHashSet<>();
        for (String n : byName.keySet()) {
            if (system.contains(n)) {
                loaded.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.SYSTEM, "系统必需", null, null));
            } else if (pinned.contains(n)) {
                loaded.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.PINNED, "始终加载", null, null));
            } else {
                List<String> needs = config.after().get(n);
                if (needs != null && !needs.isEmpty() && (sessionCalled == null || needs.stream().noneMatch(sessionCalled::contains))) {
                    gated.add(n);
                    skipped.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC,
                            "本会话还没有调用过 " + String.join("、", needs) + "，不加载", null, null));
                } else {
                    optional.add(n);
                }
            }
        }
        Double noToolScore = null;
        String fallback = null;
        int calls = 0;
        int cached = 0;
        int reused = 0;
        List<String> clauses = List.of();
        Set<String> scored = new LinkedHashSet<>();
        if (!optional.isEmpty() && config.maxDynamic() > 0 && query != null && !query.isBlank()) {
            String key = vectors == null ? null : vectors.modelKey();
            if (key == null) {
                fallback = "没有可用的向量模型";
            } else {
                Map<String, String> purposes = new LinkedHashMap<>();
                for (String n : optional) {
                    purposes.put(n, purpose(byName.get(n)));
                }
                List<String> noTool = noToolTexts(config);
                Set<String> texts = new LinkedHashSet<>(purposes.values());
                for (String n : optional) {
                    texts.addAll(config.examples().getOrDefault(n, List.of()));
                    texts.addAll(config.negatives().getOrDefault(n, List.of()));
                }
                texts.addAll(noTool);
                String q = query.strip();
                q = q.length() > 200 ? q.substring(0, 200) : q;
                clauses = clauses(q);
                // 问题和分句：先查本次请求复用缓存
                Map<String, float[]> qvs = new LinkedHashMap<>();
                List<String> batch = new ArrayList<>();
                for (String c : clauses) {
                    float[] v = RequestVectorCache.get(key, c);
                    if (v != null) {
                        qvs.put(c, v);
                        reused++;
                    } else {
                        batch.add(c);
                    }
                }
                List<String> missing = new ArrayList<>();
                for (String t : texts) {
                    if (cache.get(key + "\u0001" + t) == null) {
                        missing.add(t);
                    } else {
                        cached++;
                    }
                }
                int room = Math.max(0, MAX_SYNC_TEXTS - batch.size());
                List<String> later = missing.size() > room ? new ArrayList<>(missing.subList(room, missing.size())) : List.of();
                batch.addAll(missing.subList(0, Math.min(room, missing.size())));
                if (!later.isEmpty()) {
                    warmAsync(key, later, config.timeoutMs());
                }
                try {
                    if (!batch.isEmpty()) {
                        calls = 1;
                        List<float[]> vs = vectors.embed(batch, config.timeoutMs());
                        if (vs == null || vs.size() != batch.size()) {
                            throw new IllegalStateException("向量条数不对");
                        }
                        for (int i = 0; i < batch.size(); i++) {
                            String t = batch.get(i);
                            if (clauses.contains(t) && !qvs.containsKey(t)) {
                                qvs.put(t, vs.get(i));
                                RequestVectorCache.put(key, t, vs.get(i));
                            }
                            if (texts.contains(t)) {
                                cache.put(key + "\u0001" + t, vs.get(i));
                            }
                        }
                    }
                } catch (RuntimeException e) {
                    fallback = "向量服务不可用（" + shortMessage(e) + "）";
                    log.warn("工具语义选择失败，按设置回退: {}", e.getMessage());
                }
                if (fallback == null && qvs.size() == clauses.size()) {
                    // 每个工具取最好的一句：分数和它领先「不需要工具」的差值都按这一句算
                    Map<String, double[]> best = new LinkedHashMap<>();
                    double noToolOfBest = -1;
                    for (String c : clauses) {
                        float[] qv = qvs.get(c);
                        Double nt = best(qv, noTool, key);
                        double ntv = nt == null ? 0 : nt;
                        noToolOfBest = Math.max(noToolOfBest, ntv);
                        for (String n : optional) {
                            float[] pv = cache.get(key + "\u0001" + purposes.get(n));
                            if (pv == null) {
                                continue;
                            }
                            double p = cosine(qv, pv);
                            Double ex = best(qv, config.examples().getOrDefault(n, List.of()), key);
                            Double neg = best(qv, config.negatives().getOrDefault(n, List.of()), key);
                            double s = ex == null ? p : PURPOSE_WEIGHT * p + (1 - PURPOSE_WEIGHT) * ex;
                            boolean confused = neg != null && neg >= (ex == null ? p : ex);
                            double[] prev = best.get(n);
                            if (prev == null || s - ntv > prev[1]) {
                                best.put(n, new double[]{s, s - ntv, ntv, confused ? 1 : 0});
                            }
                        }
                    }
                    noToolScore = noToolOfBest;
                    List<ToolLoadPlan.Entry> passed = new ArrayList<>();
                    for (String n : optional) {
                        double[] b = best.get(n);
                        if (b == null) {
                            skipped.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC, "工具画像还在后台准备，本轮不加载", null, null));
                            continue;
                        }
                        scored.add(n);
                        if (b[3] > 0) {
                            skipped.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC, "更像设置里的易混淆说法", b[0], null));
                        } else if (b[0] < config.minScore()) {
                            skipped.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC,
                                    "相关度低于 " + ToolLoadPlan.fmt(config.minScore()), b[0], null));
                        } else if (b[1] < config.margin()) {
                            skipped.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC,
                                    "没有明显领先「不需要工具」（" + ToolLoadPlan.fmt(b[2]) + "）", b[0], null));
                        } else {
                            passed.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC, "和问题相关", b[0], null));
                        }
                    }
                    passed.sort((a, b) -> Double.compare(b.score(), a.score()));
                    for (int i = 0; i < passed.size(); i++) {
                        ToolLoadPlan.Entry e = passed.get(i);
                        if (i < config.maxDynamic() && e.score() >= passed.get(0).score() - CLOSE_GAP) {
                            loaded.add(e);
                        } else {
                            skipped.add(new ToolLoadPlan.Entry(e.name(), e.kind(),
                                    i >= config.maxDynamic() ? "超过最多动态加载 " + config.maxDynamic() + " 个" : "明显不如第一名",
                                    e.score(), null));
                        }
                    }
                }
            }
            if (fallback != null) {
                boolean all = ToolLoadingConfig.ON_ERROR_ALL.equals(config.onError());
                for (String n : optional) {
                    if (all) {
                        loaded.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC, fallback + "，按设置全部加载", null, null));
                    } else {
                        skipped.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC, fallback + "，按设置不加载", null, null));
                    }
                }
            }
        } else if (!optional.isEmpty()) {
            for (String n : optional) {
                skipped.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC,
                        config.maxDynamic() == 0 ? "最多动态加载为 0" : "问题为空", null, null));
            }
        }
        // 依赖完整性：选中的工具连同它要的工具成组加载（可传递）；要的工具本轮不可用时，这个工具也不加载，
        // 不发残缺的一组让模型做到一半
        Set<String> names = new LinkedHashSet<>();
        loaded.forEach(e -> names.add(e.name()));
        List<ToolLoadPlan.Entry> finalLoaded = new ArrayList<>();
        for (ToolLoadPlan.Entry e : loaded) {
            if (e.kind() != ToolLoadPlan.Kind.DYNAMIC) {
                finalLoaded.add(e);
                continue;
            }
            List<String> broken = new ArrayList<>();
            List<String> group = closure(e.name(), config.requires());
            for (String dep : group) {
                if (!byName.containsKey(dep)) {
                    broken.add(dep);
                }
            }
            if (!broken.isEmpty()) {
                skipped.add(new ToolLoadPlan.Entry(e.name(), e.kind(),
                        "需要的 " + String.join("、", broken) + " 本轮不可用，不单独加载", e.score(), null));
            } else {
                finalLoaded.add(e);
            }
        }
        Set<String> kept = new LinkedHashSet<>();
        finalLoaded.forEach(e -> kept.add(e.name()));
        for (ToolLoadPlan.Entry e : new ArrayList<>(finalLoaded)) {
            for (String dep : closure(e.name(), config.requires())) {
                if (byName.containsKey(dep) && kept.add(dep)) {
                    finalLoaded.add(new ToolLoadPlan.Entry(dep, ToolLoadPlan.Kind.DEPENDENCY, e.name() + " 需要", null, e.name()));
                    skipped.removeIf(s -> s.name().equals(dep));
                }
            }
            if (e.kind() == ToolLoadPlan.Kind.PINNED) {
                for (String dep : closure(e.name(), config.requires())) {
                    if (!byName.containsKey(dep)) {
                        skipped.add(new ToolLoadPlan.Entry(dep, ToolLoadPlan.Kind.DEPENDENCY,
                                "始终加载的 " + e.name() + " 需要它，但本轮不可用", null, e.name()));
                    }
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : byName.entrySet()) {
            if (kept.contains(e.getKey())) {
                out.add(e.getValue());
            }
        }
        // 可补充：可用、打过分（或因故障没打分）、依赖齐全、不受「先调用过」限制、本轮没下发的工具
        List<String> reserve = new ArrayList<>();
        for (String n : optional) {
            if (!kept.contains(n) && !gated.contains(n)
                    && closure(n, config.requires()).stream().allMatch(byName::containsKey)) {
                reserve.add(n);
            }
        }
        return new ToolLoadPlan(ToolLoadingConfig.AUTO, out, finalLoaded, skipped, noToolScore, fallback, byName.size(),
                calls, cached, System.currentTimeMillis() - start, reserve, reused, clauses);
    }

    public static List<String> dependencies(String name, Map<String, List<String>> requires) {
        return closure(name, requires == null ? Map.of() : requires);
    }

    /** 工具要的全部依赖（传递，去环），不含自己 */
    static List<String> closure(String name, Map<String, List<String>> requires) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        seen.add(name);
        Deque<String> q = new ArrayDeque<>(requires.getOrDefault(name, List.of()));
        while (!q.isEmpty()) {
            String d = q.poll();
            if (seen.add(d)) {
                out.add(d);
                q.addAll(requires.getOrDefault(d, List.of()));
            }
        }
        return out;
    }

    /** 整句加上拆出来的分句（最多 4 句）；有否定开头的分句时只用其余分句 */
    static List<String> clauses(String q) {
        List<String> parts = new ArrayList<>();
        for (String p : SPLIT.split(q)) {
            String s = p.strip();
            if (s.length() >= 2) {
                parts.add(s);
            }
        }
        if (parts.size() <= 1) {
            return List.of(q);
        }
        List<String> keep = parts.stream().filter(p -> !NEGATED.matcher(p).find()).toList();
        List<String> out = new ArrayList<>();
        if (keep.size() == parts.size()) {
            out.add(q);
        }
        for (String p : keep.isEmpty() ? List.of(q) : keep) {
            if (out.size() < MAX_CLAUSES && !out.contains(p)) {
                out.add(p);
            }
        }
        return out;
    }

    private static List<String> noToolTexts(ToolLoadingConfig config) {
        List<String> noTool = new ArrayList<>(PLATFORM_NO_TOOL);
        config.noTool().forEach(s -> {
            if (!noTool.contains(s)) {
                noTool.add(s);
            }
        });
        return noTool;
    }

    /**
     * 后台预计算一个智能体的工具画像向量（用途、示例、易混淆说法、不需要工具的说法），已缓存的跳过。
     * 返回这次新算了几条；没有向量模型或出错时返回 -1。
     */
    public int warm(List<Map<String, Object>> candidates, ToolLoadingConfig config) {
        String key = vectors == null ? null : vectors.modelKey();
        if (key == null || candidates == null || config == null || !config.auto()) {
            return key == null ? -1 : 0;
        }
        Set<String> texts = new LinkedHashSet<>();
        for (Map<String, Object> t : candidates) {
            String n = ToolLoadPlan.nameOf(t);
            texts.add(purpose(t));
            texts.addAll(config.examples().getOrDefault(n, List.of()));
            texts.addAll(config.negatives().getOrDefault(n, List.of()));
        }
        texts.addAll(noToolTexts(config));
        List<String> missing = texts.stream().filter(t -> cache.get(key + "\u0001" + t) == null).toList();
        try {
            embedInto(key, missing, Math.max(config.timeoutMs(), 10000));
            return missing.size();
        } catch (RuntimeException e) {
            log.warn("工具画像预计算失败: {}", e.getMessage());
            return -1;
        }
    }

    private void warmAsync(String key, List<String> texts, int timeoutMs) {
        List<String> todo = texts.stream().filter(t -> warming.add(key + "\u0001" + t)).toList();
        if (todo.isEmpty()) {
            return;
        }
        warmer.submit(() -> {
            try {
                embedInto(key, todo, Math.max(timeoutMs, 10000));
            } catch (RuntimeException e) {
                log.warn("工具画像后台预计算失败: {}", e.getMessage());
            } finally {
                todo.forEach(t -> warming.remove(key + "\u0001" + t));
            }
        });
    }

    private void embedInto(String key, List<String> texts, int timeoutMs) {
        for (int i = 0; i < texts.size(); i += WARM_BATCH) {
            List<String> part = texts.subList(i, Math.min(texts.size(), i + WARM_BATCH));
            List<float[]> vs = vectors.embed(part, timeoutMs);
            if (vs == null || vs.size() != part.size()) {
                throw new IllegalStateException("向量条数不对");
            }
            // 换了向量模型（键变了）就不写旧结果，避免旧画像覆盖新版本
            if (!key.equals(vectors.modelKey())) {
                return;
            }
            for (int j = 0; j < part.size(); j++) {
                cache.put(key + "\u0001" + part.get(j), vs.get(j));
            }
        }
    }

    /** 工具画像的用途部分：函数名、说明、参数说明；不含参数值、鉴权信息，截到 300 字 */
    static String purpose(Map<String, Object> def) {
        StringBuilder sb = new StringBuilder();
        if (def != null && def.get("function") instanceof Map<?, ?> fn) {
            Object desc = fn.get("description");
            sb.append(desc == null ? String.valueOf(fn.get("name")) : String.valueOf(desc).strip());
            if (fn.get("parameters") instanceof Map<?, ?> params && params.get("properties") instanceof Map<?, ?> props) {
                int n = 0;
                for (Map.Entry<?, ?> p : props.entrySet()) {
                    if (n++ >= 6) {
                        break;
                    }
                    if (p.getValue() instanceof Map<?, ?> pm && pm.get("description") != null) {
                        String d = String.valueOf(pm.get("description")).strip();
                        sb.append("；").append(d.length() > 40 ? d.substring(0, 40) : d);
                    }
                }
            }
        }
        String s = sb.toString();
        return s.length() > 300 ? s.substring(0, 300) : s;
    }

    private Double best(float[] qv, List<String> texts, String key) {
        Double best = null;
        for (String t : texts) {
            float[] v = cache.get(key + "\u0001" + t);
            if (v != null) {
                double c = cosine(qv, v);
                if (best == null || c > best) {
                    best = c;
                }
            }
        }
        return best;
    }

    static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length || a.length == 0) {
            return 0;
        }
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : dot / Math.sqrt(na * nb);
    }

    private static String shortMessage(RuntimeException e) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return m.length() > 60 ? m.substring(0, 60) : m;
    }

    /** 测试用 */
    int cacheSize() {
        return cache.size();
    }
}
