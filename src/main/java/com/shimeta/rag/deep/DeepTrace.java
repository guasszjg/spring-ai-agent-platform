package com.shimeta.rag.deep;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 从保存的调用链路里读出深度检索的结果，给运营看板、纠错和评测用 */
public final class DeepTrace {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record Item(String id, String kbId, String source, String snippet, String query) {
    }

    public record Gap(String entity, String field, String reason) {
    }

    public record Conflict(String entity, String field, List<String> values, List<String> evidenceIds) {
    }

    public record Summary(String stopReason, List<Item> evidence, List<Gap> missing, List<Conflict> conflicts,
                          int retrievals, int modelRequests) {

        public boolean partial() {
            return !missing.isEmpty() || !conflicts.isEmpty() || !"SATISFIED".equals(stopReason);
        }
    }

    private DeepTrace() {
    }

    /** 这一轮没走深度检索的查资料流程时返回 null */
    public static Summary parse(String traceJson) {
        if (traceJson == null || !traceJson.contains("DEEP_RESULT")) {
            return null;
        }
        try {
            return read(MAPPER.readTree(traceJson));
        } catch (Exception e) {
            return null;
        }
    }

    private static Summary read(JsonNode trace) {
        String stop = null;
        List<Item> evidence = new ArrayList<>();
        List<Gap> missing = new ArrayList<>();
        List<Conflict> conflicts = new ArrayList<>();
        int retrievals = 0;
        int models = 0;
        for (JsonNode step : trace.path("steps")) {
            JsonNode d = step.path("detail");
            switch (step.path("stage").asText()) {
                case "DEEP_ROUND" -> {
                    retrievals++;
                    for (JsonNode e : d.path("newEvidence")) {
                        evidence.add(new Item(e.path("id").asText(), e.path("kbId").asText(), e.path("source").asText(),
                                e.path("snippet").asText(), d.path("query").asText()));
                    }
                }
                case "DEEP_RESULT" -> {
                    stop = d.path("stopReason").asText(null);
                    for (JsonNode m : d.path("missing")) {
                        missing.add(new Gap(m.path("entity").asText(null), m.path("field").asText(),
                                m.path("reason").asText()));
                    }
                    for (JsonNode c : d.path("conflicts")) {
                        conflicts.add(new Conflict(c.path("entity").asText(null), c.path("field").asText(),
                                texts(c.path("values")), texts(c.path("evidenceIds"))));
                    }
                }
                case "DEEP_ANSWER" -> models = d.path("modelRequests").asInt(0);
                default -> {
                }
            }
        }
        return stop == null ? null : new Summary(stop, evidence, missing, conflicts, retrievals, models);
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    /** 运营看板的几个数：次数、部分回答率、缺口最多的字段、冲突最多的来源、平均调用次数 */
    public static Map<String, Object> stats(List<String> traces) {
        int total = 0;
        int partial = 0;
        long retrievals = 0;
        long models = 0;
        Map<String, Integer> fields = new LinkedHashMap<>();
        Map<String, Integer> sources = new LinkedHashMap<>();
        for (String json : traces) {
            Summary s = parse(json);
            if (s == null) {
                continue;
            }
            total++;
            partial += s.partial() ? 1 : 0;
            retrievals += s.retrievals();
            models += s.modelRequests();
            s.missing().forEach(g -> fields.merge(g.field(), 1, Integer::sum));
            s.conflicts().forEach(c -> s.evidence().stream().filter(e -> c.evidenceIds().contains(e.id()))
                    .map(Item::source).distinct().forEach(src -> sources.merge(src, 1, Integer::sum)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("partialRate", total == 0 ? null : Math.round(partial * 1000.0 / total) / 1000.0);
        out.put("avgRetrievals", total == 0 ? null : Math.round(retrievals * 10.0 / total) / 10.0);
        out.put("avgModelRequests", total == 0 ? null : Math.round(models * 10.0 / total) / 10.0);
        out.put("topMissing", top(fields));
        out.put("topConflicts", top(sources));
        return out;
    }

    private static List<Map<String, Object>> top(Map<String, Integer> counts) {
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                .limit(5).map(e -> Map.<String, Object>of("name", e.getKey(), "count", e.getValue())).toList();
    }
}
