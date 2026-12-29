package com.shimeta.service.tool;

import com.shimeta.model.EmbeddingConfig;
import com.shimeta.service.EmbeddingConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 动态工具加载：智能加载（AUTO）时，用当前激活的文本向量模型比较问题和每个工具的用途、示例，
 * 再和「不需要工具」的说法比，只把明显相关的工具发给模型，允许一个都不带。
 * <ul>
 *   <li>不调用大模型，不维护业务关键词；分数是余弦相似度，不是概率，阈值按向量模型校准；</li>
 *   <li>只用真实向量：没有激活的向量模型、超时或出错时不用哈希投影凑数，按设置回退（默认不带可选工具）；</li>
 *   <li>工具画像（用途、示例）的向量按「模型 + 文本」缓存，一次请求最多一次向量请求（问题 + 还没缓存的画像一起发）；</li>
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
    static final int MAX_BATCH = 48;
    static final int CACHE_LIMIT = 5000;

    private final Vectors vectors;
    private final Map<String, float[]> cache = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
                    return size() > CACHE_LIMIT;
                }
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
                EmbeddingConfig c = active();
                return c == null ? null : c.getId() + "|" + c.getModelName() + "|" + c.getDimension();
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

    /**
     * @param query        用户问题
     * @param candidates   本轮可用的工具定义（已按授权、平台可用、智能体勾选、通道能力过滤）
     * @param systemNames  系统必需的工具（load_skill、search_knowledge），始终保留
     * @param config       工具加载设置
     * @param sessionCalled 本会话近期调用过的工具（用于「先有结果才可用」的工具）
     */
    public ToolLoadPlan plan(String query, List<Map<String, Object>> candidates, Collection<String> systemNames,
                             ToolLoadingConfig config, Set<String> sessionCalled) {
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
            return new ToolLoadPlan(ToolLoadingConfig.ALL, defs, all, List.of(), null, null, defs.size(), 0, 0, 0);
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
        Set<String> pinned = new LinkedHashSet<>(config.pinned());
        List<String> optional = new ArrayList<>();
        for (String n : byName.keySet()) {
            if (system.contains(n)) {
                loaded.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.SYSTEM, "系统必需", null, null));
            } else if (pinned.contains(n)) {
                loaded.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.PINNED, "始终加载", null, null));
            } else {
                List<String> needs = config.after().get(n);
                if (needs != null && !needs.isEmpty() && (sessionCalled == null || needs.stream().noneMatch(sessionCalled::contains))) {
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
        if (!optional.isEmpty() && config.maxDynamic() > 0 && query != null && !query.isBlank()) {
            String key = vectors == null ? null : vectors.modelKey();
            if (key == null) {
                fallback = "没有可用的向量模型";
            } else {
                Map<String, String> purposes = new LinkedHashMap<>();
                for (String n : optional) {
                    purposes.put(n, purpose(byName.get(n)));
                }
                List<String> noTool = new ArrayList<>(PLATFORM_NO_TOOL);
                config.noTool().forEach(s -> {
                    if (!noTool.contains(s)) {
                        noTool.add(s);
                    }
                });
                Set<String> texts = new LinkedHashSet<>(purposes.values());
                optional.forEach(n -> texts.addAll(config.examples().getOrDefault(n, List.of())));
                texts.addAll(noTool);
                String q = query.strip();
                q = q.length() > 200 ? q.substring(0, 200) : q;
                List<String> missing = new ArrayList<>();
                for (String t : texts) {
                    if (cache.get(key + "\u0001" + t) == null) {
                        missing.add(t);
                    } else {
                        cached++;
                    }
                }
                List<String> batch = new ArrayList<>();
                batch.add(q);
                batch.addAll(missing.subList(0, Math.min(MAX_BATCH - 1, missing.size())));
                float[] qv = null;
                try {
                    calls = 1;
                    List<float[]> vs = vectors.embed(batch, config.timeoutMs());
                    if (vs == null || vs.size() != batch.size()) {
                        throw new IllegalStateException("向量条数不对");
                    }
                    qv = vs.get(0);
                    for (int i = 1; i < batch.size(); i++) {
                        cache.put(key + "\u0001" + batch.get(i), vs.get(i));
                    }
                } catch (RuntimeException e) {
                    fallback = "向量服务不可用（" + shortMessage(e) + "）";
                    log.warn("工具语义选择失败，按设置回退: {}", e.getMessage());
                }
                if (qv != null) {
                    noToolScore = best(qv, noTool, key);
                    List<ToolLoadPlan.Entry> passed = new ArrayList<>();
                    for (String n : optional) {
                        float[] pv = cache.get(key + "\u0001" + purposes.get(n));
                        if (pv == null) {
                            skipped.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC, "工具画像还没准备好，本轮不加载", null, null));
                            continue;
                        }
                        double p = cosine(qv, pv);
                        Double ex = best(qv, config.examples().getOrDefault(n, List.of()), key);
                        double s = ex == null ? p : PURPOSE_WEIGHT * p + (1 - PURPOSE_WEIGHT) * ex;
                        if (s < config.minScore()) {
                            skipped.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC,
                                    "相关度低于 " + ToolLoadPlan.fmt(config.minScore()), s, null));
                        } else if (s < noToolScore + config.margin()) {
                            skipped.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC,
                                    "没有明显领先「不需要工具」（" + ToolLoadPlan.fmt(noToolScore) + "）", s, null));
                        } else {
                            passed.add(new ToolLoadPlan.Entry(n, ToolLoadPlan.Kind.DYNAMIC, "和问题相关", s, null));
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
        // 依赖：选中的工具一起带上它要的工具（成组保留，不拆成残缺步骤）
        Set<String> names = new LinkedHashSet<>();
        loaded.forEach(e -> names.add(e.name()));
        for (ToolLoadPlan.Entry e : new ArrayList<>(loaded)) {
            for (String dep : config.requires().getOrDefault(e.name(), List.of())) {
                if (byName.containsKey(dep) && names.add(dep)) {
                    loaded.add(new ToolLoadPlan.Entry(dep, ToolLoadPlan.Kind.DEPENDENCY, e.name() + " 需要", null, e.name()));
                    skipped.removeIf(s -> s.name().equals(dep));
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : byName.entrySet()) {
            if (names.contains(e.getKey())) {
                out.add(e.getValue());
            }
        }
        return new ToolLoadPlan(ToolLoadingConfig.AUTO, out, loaded, skipped, noToolScore, fallback, byName.size(),
                calls, cached, System.currentTimeMillis() - start);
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
