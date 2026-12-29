package com.shimeta.service.tool;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 智能体的「工具加载」设置（agents.tool_loading，版本化 JSON）。
 * <ul>
 *   <li>mode：ALL 全量加载（默认，老智能体和没配置的都按这个，行为不变）；AUTO 智能加载，按问题挑选，允许一个都不带；</li>
 *   <li>pinned：始终加载的工具（函数名），只对已勾选、可用的工具生效，单独计数；</li>
 *   <li>maxDynamic：最多动态加载几个可选工具（不含始终加载和系统工具），不要求凑满；</li>
 *   <li>examples：每个工具的语义示例（用户会怎么说）；negatives：每个工具容易混淆、但不该加载它的说法；
 *       noTool：不需要工具的说法（对照样本）；</li>
 *   <li>requires：选中 A 时一起加载的依赖工具；after：只有本会话先调用过所列工具后才可用的工具（如「选第二家」要先有候选）；</li>
 *   <li>minScore、margin：最低相关度和领先「不需要工具」的差值；timeoutMs：向量请求超时；
 *       onError：向量服务不可用时可选工具怎么办（NONE 不带，ALL 预算够时全带）。</li>
 * </ul>
 */
public record ToolLoadingConfig(int version, String mode, List<String> pinned, int maxDynamic,
                                Map<String, List<String>> examples, Map<String, List<String>> negatives, List<String> noTool,
                                Map<String, List<String>> requires, Map<String, List<String>> after,
                                double minScore, double margin, int timeoutMs, String onError) {

    public static final String ALL = "ALL";
    public static final String AUTO = "AUTO";
    public static final String ON_ERROR_NONE = "NONE";
    public static final String ON_ERROR_ALL = "ALL";

    public static final int DEFAULT_MAX_DYNAMIC = 2;
    /**
     * 默认值用 208 板卡的 Qwen3-Embedding-0.6B 在 61 条中文问法上校准（校准、验收各一半）：
     * 必选工具召回 93.8%，纯咨询误加载 3.1%。换向量模型后要重新校准。
     */
    public static final double DEFAULT_MIN_SCORE = 0.43;
    public static final double DEFAULT_MARGIN = 0.01;
    public static final int DEFAULT_TIMEOUT_MS = 3000;

    static final int MAX_PINNED = 20;
    static final int MAX_EXAMPLES_PER_TOOL = 12;
    static final int MAX_NO_TOOL = 40;
    static final int MAX_TEXT = 80;

    private static final ObjectMapper JSON = new ObjectMapper();

    public static ToolLoadingConfig defaults() {
        return new ToolLoadingConfig(1, ALL, List.of(), DEFAULT_MAX_DYNAMIC, Map.of(), Map.of(), List.of(), Map.of(), Map.of(),
                DEFAULT_MIN_SCORE, DEFAULT_MARGIN, DEFAULT_TIMEOUT_MS, ON_ERROR_NONE);
    }

    public boolean auto() {
        return AUTO.equals(mode);
    }

    /** 读设置；为空、格式不对时按全量加载（不让坏配置拖垮对话） */
    public static ToolLoadingConfig parse(String json) {
        if (json == null || json.isBlank()) {
            return defaults();
        }
        try {
            return validate(json);
        } catch (IllegalArgumentException e) {
            return defaults();
        }
    }

    /** 保存前校验并整理成规范 JSON；不合法时抛 IllegalArgumentException（说明哪里不对） */
    public static String normalizeJson(String json) {
        ToolLoadingConfig c = validate(json);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", 1);
        out.put("mode", c.mode());
        out.put("pinned", c.pinned());
        out.put("maxDynamic", c.maxDynamic());
        out.put("examples", c.examples());
        out.put("negatives", c.negatives());
        out.put("noTool", c.noTool());
        out.put("requires", c.requires());
        out.put("after", c.after());
        out.put("minScore", c.minScore());
        out.put("margin", c.margin());
        out.put("timeoutMs", c.timeoutMs());
        out.put("onError", c.onError());
        try {
            return JSON.writeValueAsString(out);
        } catch (Exception e) {
            throw new IllegalArgumentException("工具加载设置无法保存");
        }
    }

    public static ToolLoadingConfig validate(String json) {
        Map<String, Object> raw;
        try {
            raw = JSON.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception e) {
            throw new IllegalArgumentException("工具加载设置格式不对");
        }
        String mode = String.valueOf(raw.getOrDefault("mode", ALL)).toUpperCase(Locale.ROOT);
        if (!ALL.equals(mode) && !AUTO.equals(mode)) {
            throw new IllegalArgumentException("工具加载方式只能是 ALL 或 AUTO");
        }
        List<String> pinned = names(raw.get("pinned"), MAX_PINNED, "始终加载");
        int maxDynamic = intValue(raw.get("maxDynamic"), DEFAULT_MAX_DYNAMIC);
        if (maxDynamic < 0 || maxDynamic > 8) {
            throw new IllegalArgumentException("最多动态加载要在 0～8 之间");
        }
        Map<String, List<String>> examples = textMap(raw.get("examples"), MAX_EXAMPLES_PER_TOOL, "语义示例");
        Map<String, List<String>> negatives = textMap(raw.get("negatives"), MAX_EXAMPLES_PER_TOOL, "易混淆的说法");
        List<String> noTool = texts(raw.get("noTool"), MAX_NO_TOOL, "不需要工具的说法");
        Map<String, List<String>> requires = nameMap(raw.get("requires"), "依赖");
        Map<String, List<String>> after = nameMap(raw.get("after"), "前置调用");
        for (Map.Entry<String, List<String>> e : requires.entrySet()) {
            if (e.getValue().contains(e.getKey())) {
                throw new IllegalArgumentException("工具「" + e.getKey() + "」不能依赖自己");
            }
        }
        double minScore = doubleValue(raw.get("minScore"), DEFAULT_MIN_SCORE);
        double margin = doubleValue(raw.get("margin"), DEFAULT_MARGIN);
        if (minScore < 0 || minScore > 1 || margin < 0 || margin > 0.5) {
            throw new IllegalArgumentException("最低相关度要在 0～1、领先差值要在 0～0.5 之间");
        }
        int timeoutMs = intValue(raw.get("timeoutMs"), DEFAULT_TIMEOUT_MS);
        if (timeoutMs < 300 || timeoutMs > 20000) {
            throw new IllegalArgumentException("向量超时要在 300～20000 毫秒之间");
        }
        String onError = String.valueOf(raw.getOrDefault("onError", ON_ERROR_NONE)).toUpperCase(Locale.ROOT);
        if (!ON_ERROR_NONE.equals(onError) && !ON_ERROR_ALL.equals(onError)) {
            throw new IllegalArgumentException("向量服务不可用时的处理只能是 NONE 或 ALL");
        }
        return new ToolLoadingConfig(1, mode, pinned, maxDynamic, examples, negatives, noTool, requires, after,
                minScore, margin, timeoutMs, onError);
    }

    private static int intValue(Object v, int def) {
        if (v == null) {
            return def;
        }
        try {
            return v instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("数值格式不对：" + v);
        }
    }

    private static double doubleValue(Object v, double def) {
        if (v == null) {
            return def;
        }
        try {
            return v instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("数值格式不对：" + v);
        }
    }

    private static List<String> names(Object v, int max, String what) {
        List<String> out = new ArrayList<>(new LinkedHashSet<>(texts(v, max, what)));
        for (String n : out) {
            if (!n.matches("[A-Za-z0-9_\\-.\\u4e00-\\u9fa5 ]{1,120}")) {
                throw new IllegalArgumentException(what + "里的工具名不对：" + n);
            }
        }
        return out;
    }

    private static List<String> texts(Object v, int max, String what) {
        if (v == null) {
            return List.of();
        }
        if (!(v instanceof List<?> list)) {
            throw new IllegalArgumentException(what + "要是列表");
        }
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            String s = o == null ? "" : String.valueOf(o).strip();
            if (s.isEmpty()) {
                continue;
            }
            if (s.length() > MAX_TEXT) {
                throw new IllegalArgumentException(what + "每条不超过 " + MAX_TEXT + " 字：" + s.substring(0, 20) + "…");
            }
            if (!out.contains(s)) {
                out.add(s);
            }
        }
        if (out.size() > max) {
            throw new IllegalArgumentException(what + "最多 " + max + " 条");
        }
        return List.copyOf(out);
    }

    private static Map<String, List<String>> textMap(Object v, int max, String what) {
        if (v == null) {
            return Map.of();
        }
        if (!(v instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException(what + "格式不对");
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            List<String> list = texts(e.getValue(), max, what);
            if (!list.isEmpty()) {
                out.put(String.valueOf(e.getKey()).strip(), list);
            }
        }
        return out;
    }

    private static Map<String, List<String>> nameMap(Object v, String what) {
        if (v == null) {
            return Map.of();
        }
        if (!(v instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException(what + "格式不对");
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            List<String> list = names(e.getValue(), 8, what);
            if (!list.isEmpty()) {
                out.put(String.valueOf(e.getKey()).strip(), list);
            }
        }
        return out;
    }
}
