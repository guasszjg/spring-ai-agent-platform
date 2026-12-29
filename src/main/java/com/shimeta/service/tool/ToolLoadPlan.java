package com.shimeta.service.tool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一次请求的工具加载结果（请求级、不可变）：发给模型的工具定义、每个工具为什么加载或没加载、相关度和回退情况。
 * 系统提示里的工具指引、发送的 tools、执行白名单、调用链都用这同一份结果。
 */
public record ToolLoadPlan(String mode, List<Map<String, Object>> tools, List<Entry> loaded, List<Entry> skipped,
                           Double noToolScore, String fallback, int candidateCount, int embeddingCalls,
                           int cachedVectors, long elapsedMs, List<String> reserve, int reusedVectors,
                           List<String> clauses) {

    public enum Kind { SYSTEM("系统必需"), PINNED("始终加载"), DYNAMIC("按问题加载"), DEPENDENCY("依赖"), ALL("全量加载");

        public final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    /** 一个工具：函数名、类别、原因、相关度（没算时为 null）、因谁而加载（依赖时） */
    public record Entry(String name, Kind kind, String reason, Double score, String parent) {
    }

    public ToolLoadPlan {
        tools = List.copyOf(tools);
        loaded = List.copyOf(loaded);
        skipped = List.copyOf(skipped);
        reserve = reserve == null ? List.of() : List.copyOf(reserve);
        clauses = clauses == null ? List.of() : List.copyOf(clauses);
    }

    public Set<String> functionNames() {
        Set<String> out = new LinkedHashSet<>();
        for (Map<String, Object> t : tools) {
            String n = nameOf(t);
            if (n != null) {
                out.add(n);
            }
        }
        return out;
    }

    public boolean auto() {
        return ToolLoadingConfig.AUTO.equals(mode);
    }

    /**
     * 还有能为知识库让出预算的工具：只有向量不可用时按设置全部带上的（没有相关度）。
     * 按相关度选中的工具说明问题本身要用工具，不为检索让位。
     */
    public boolean canTrim() {
        return loaded.stream().anyMatch(e -> e.kind() == Kind.DYNAMIC && e.score() == null);
    }

    /**
     * 去掉一个没有相关度的按问题加载的工具（连同只因它加载的依赖），用于给知识库让出预算。
     */
    public ToolLoadPlan trimLowest(String reason) {
        Entry worst = null;
        for (Entry e : loaded) {
            if (e.kind() == Kind.DYNAMIC && e.score() == null) {
                worst = e;
            }
        }
        if (worst == null) {
            return this;
        }
        String w = worst.name();
        Set<String> stillNeeded = new LinkedHashSet<>();
        for (Entry e : loaded) {
            if (e.kind() == Kind.DYNAMIC && !e.name().equals(w)) {
                stillNeeded.add(e.name());
            }
        }
        List<Entry> keep = new ArrayList<>();
        List<Entry> drop = new ArrayList<>(skipped);
        for (Entry e : loaded) {
            boolean orphan = e.kind() == Kind.DEPENDENCY && w.equals(e.parent()) && !stillNeeded.contains(e.name());
            if (e.name().equals(w) || orphan) {
                drop.add(new Entry(e.name(), e.kind(), reason, e.score(), e.parent()));
            } else {
                keep.add(e);
            }
        }
        Set<String> names = new LinkedHashSet<>();
        keep.forEach(e -> names.add(e.name()));
        List<Map<String, Object>> defs = tools.stream().filter(t -> names.contains(nameOf(t))).toList();
        List<String> res = new ArrayList<>(reserve);
        drop.stream().filter(e -> e.kind() == Kind.DYNAMIC || e.kind() == Kind.DEPENDENCY)
                .forEach(e -> {
                    if (!res.contains(e.name())) {
                        res.add(e.name());
                    }
                });
        return new ToolLoadPlan(mode, defs, keep, drop, noToolScore, fallback, candidateCount, embeddingCalls,
                cachedVectors, elapsedMs, res, reusedVectors, clauses);
    }

    private static double score(Entry e) {
        return e.score() == null ? -1 : e.score();
    }

    public static String nameOf(Map<String, Object> tool) {
        return tool != null && tool.get("function") instanceof Map<?, ?> fn && fn.get("name") != null
                ? String.valueOf(fn.get("name")) : null;
    }

    /** 调用链明细（不含 Key、参数值、完整提示词） */
    public Map<String, Object> traceDetail() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("loadMode", auto() ? "智能加载" : "全量加载");
        d.put("toolCandidates", candidateCount);
        d.put("loadedCount", loaded.size());
        List<String> l = new ArrayList<>();
        for (Entry e : loaded) {
            l.add(e.name() + "（" + e.kind().label + (e.score() != null ? " " + fmt(e.score()) : "")
                    + (e.reason() != null && e.kind() != Kind.ALL ? "，" + e.reason() : "") + "）");
        }
        d.put("loadedTools", l);
        if (!skipped.isEmpty()) {
            List<String> s = new ArrayList<>();
            for (Entry e : skipped) {
                s.add(e.name() + "（" + (e.score() != null ? fmt(e.score()) + "，" : "") + e.reason() + "）");
            }
            d.put("skippedTools", s);
        }
        if (noToolScore != null) {
            d.put("noToolScore", fmt(noToolScore));
        }
        if (fallback != null) {
            d.put("fallback", fallback);
        }
        if (auto()) {
            d.put("embeddingCalls", embeddingCalls);
            d.put("cachedVectors", cachedVectors);
            d.put("reusedVectors", reusedVectors);
            d.put("routeMs", elapsedMs);
            if (clauses.size() > 1) {
                d.put("clauses", clauses);
            }
            if (!reserve.isEmpty()) {
                d.put("supplementable", reserve);
            }
        }
        return d;
    }

    static String fmt(double v) {
        return String.format("%.3f", v);
    }
}
