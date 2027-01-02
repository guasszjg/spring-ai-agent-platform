package com.shimeta.rag.deep;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 工作流节点的输出：出口、已确认事实的文字、事实和缺项。facts、missing 只给名称和值，不给证据原文 */
public record NodeResult(String port, String text, List<Map<String, Object>> facts, List<Map<String, Object>> missing,
                         String coverage, String stopReason, List<Evidence> used) {

    public static NodeResult of(DeepRetrievalService.Result route, RetrievalLoop.Outcome outcome,
                                EvidenceVerifier.Review review) {
        String stop = (review.conflicts().isEmpty() ? outcome.stop() : StopReason.CONFLICT).name();
        if (outcome.stop() == StopReason.CANCELLED || outcome.stop() == StopReason.ACCESS_DENIED
                || outcome.evidence().isEmpty() && outcome.stop() == StopReason.SOURCE_FAILURE) {
            return new NodeResult("error", null, List.of(), List.of(), "ERROR", stop, List.of());
        }
        List<Map<String, Object>> facts = new ArrayList<>();
        review.facts().forEach(f -> facts.add(row(f.entity(), f.field(), "value", f.value())));
        List<Map<String, Object>> missing = new ArrayList<>();
        outcome.missing().forEach(g -> missing.add(row(g.entity(), g.field(), "reason", g.reason())));
        review.missing().forEach(g -> missing.add(row(g.entity(), g.field(), "reason", g.reason())));
        review.conflicts().forEach(c -> missing.add(row(c.entity(), c.field(), "reason", "说法不一致")));
        if (outcome.evidence().isEmpty()) {
            return new NodeResult("empty", "", facts, missing, "EMPTY", stop, List.of());
        }
        Set<String> conflicted = review.conflicts().stream().flatMap(c -> c.evidenceIds().stream())
                .collect(Collectors.toSet());
        List<Evidence> used = outcome.evidence().stream().filter(e -> !conflicted.contains(e.id())).toList();
        String text = AnswerComposer.template(route, outcome, review);
        if (text.isEmpty()) {
            text = used.stream().map(Evidence::text).collect(Collectors.joining("\n"));
        }
        boolean complete = missing.isEmpty() && outcome.stop() == StopReason.SATISFIED;
        return new NodeResult(complete ? "complete" : "partial", text, facts, missing,
                complete ? "COMPLETE" : "PARTIAL", stop, used);
    }

    private static Map<String, Object> row(String entity, String field, String key, String value) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("entity", entity == null ? "" : entity);
        row.put("field", field);
        row.put(key, value);
        return row;
    }
}
