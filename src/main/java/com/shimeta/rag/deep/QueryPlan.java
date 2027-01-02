package com.shimeta.rag.deep;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 规划模型给出的子问题。模型只能给问题文字，不能指定知识库、地址、SQL */
public record QueryPlan(List<SubQuestion> subQuestions) {

    public record SubQuestion(String id, String question, List<String> mustAnswer, List<String> dependsOn) {
    }

    static final int MAX_ITEMS = 3;
    private static final Pattern MUST_KEEP = Pattern.compile("\\d+(?:\\.\\d+)?|不|没|非|除|未");

    /** 不合法返回 null，调用方按原问题查一次 */
    public static QueryPlan parse(String reply, String original) {
        if (reply == null) {
            return null;
        }
        int from = reply.indexOf('{');
        int to = reply.lastIndexOf('}');
        if (from < 0 || to <= from) {
            return null;
        }
        List<SubQuestion> items = new ArrayList<>();
        try {
            JsonNode list = new ObjectMapper().readTree(reply.substring(from, to + 1)).path("subQuestions");
            if (!list.isArray() || list.isEmpty() || list.size() > MAX_ITEMS) {
                return null;
            }
            for (JsonNode n : list) {
                String id = n.path("id").asText("").strip();
                String question = n.path("question").asText("").strip();
                if (id.isEmpty() || question.isEmpty()) {
                    return null;
                }
                items.add(new SubQuestion(id, question, texts(n.path("mustAnswer")), texts(n.path("dependsOn"))));
            }
        } catch (Exception e) {
            return null;
        }
        return valid(items, original) ? new QueryPlan(List.copyOf(items)) : null;
    }

    private static boolean valid(List<SubQuestion> items, String original) {
        Map<String, SubQuestion> byId = new HashMap<>();
        for (SubQuestion s : items) {
            if (byId.put(s.id(), s) != null) {
                return false;
            }
        }
        for (SubQuestion s : items) {
            if (!byId.keySet().containsAll(s.dependsOn()) || cyclic(s.id(), byId, new HashSet<>())) {
                return false;
            }
        }
        String joined = String.join("\n", items.stream().map(SubQuestion::question).toList());
        Matcher m = MUST_KEEP.matcher(original);
        while (m.find()) {
            if (!joined.contains(m.group())) {
                return false;
            }
        }
        return true;
    }

    private static boolean cyclic(String id, Map<String, SubQuestion> byId, Set<String> path) {
        if (!path.add(id)) {
            return true;
        }
        for (String dep : byId.get(id).dependsOn()) {
            if (cyclic(dep, byId, path)) {
                return true;
            }
        }
        path.remove(id);
        return false;
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return List.copyOf(out);
    }
}