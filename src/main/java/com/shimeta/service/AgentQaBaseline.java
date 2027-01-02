package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentQaResult;
import com.shimeta.model.AgentQaRun;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** v4.0 步骤 01：把一个批次的多次运行汇总成「旧模式基线报告」 */
final class AgentQaBaseline {

    private AgentQaBaseline() {
    }

    private static final class Tally {
        int pass;
        int judged;
        int inContext;
        int contextKnown;
        int runs;
        long latency;
        int latencyCount;
        long calls;
        long tokens;
        String reply;
        String stopReason;

        void add(AgentQaResult r) {
            if (AgentQaResult.PASS.equals(r.getStatus()) || AgentQaResult.FAIL.equals(r.getStatus())
                    || AgentQaResult.ERROR.equals(r.getStatus())) {
                judged++;
                pass += AgentQaResult.PASS.equals(r.getStatus()) ? 1 : 0;
            }
            if (r.getInContext() != null) {
                contextKnown++;
                inContext += r.getInContext() ? 1 : 0;
            }
            if (r.getLatencyMs() != null) {
                latency += r.getLatencyMs();
                latencyCount++;
            }
            runs++;
            calls += r.getModelCalls() == null ? 0 : r.getModelCalls();
            tokens += (r.getPromptTokens() == null ? 0 : r.getPromptTokens())
                    + (r.getCompletionTokens() == null ? 0 : r.getCompletionTokens());
            if (r.getStopReason() != null) {
                stopReason = r.getStopReason();
            }
            if (r.getReply() != null) {
                reply = r.getReply();
            }
        }

        Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pass", pass);
            m.put("total", judged);
            m.put("passRate", judged == 0 ? null : Math.round(pass * 1000.0 / judged) / 1000.0);
            m.put("inContext", inContext);
            m.put("contextKnown", contextKnown);
            m.put("avgLatencyMs", latencyCount == 0 ? null : latency / latencyCount);
            m.put("modelCalls", calls);
            m.put("tokens", tokens);
            m.put("reply", reply);
            m.put("stopReason", stopReason);
            return m;
        }
    }

    static Map<String, Object> report(List<AgentQaRun> runs, Map<String, List<AgentQaResult>> results) {
        Map<String, Map<String, Tally>> cases = new LinkedHashMap<>();
        Map<String, Map<String, Object>> info = new LinkedHashMap<>();
        Map<String, Tally> modes = new LinkedHashMap<>();
        Map<String, Map<String, Tally>> categories = new LinkedHashMap<>();
        boolean finished = true;
        for (AgentQaRun run : runs) {
            String mode = run.getKnowledgeMode() == null ? Agent.KNOWLEDGE_PRE_RETRIEVE : run.getKnowledgeMode();
            finished &= !run.active();
            for (AgentQaResult r : results.getOrDefault(run.getId(), List.of())) {
                Map<String, Object> c = AgentQaEvalService.readMap(r.getCaseJson());
                info.putIfAbsent(r.getCaseId(), c);
                if (AgentQaEvalService.PENDING.equals(r.getStatus())) {
                    continue;
                }
                String category = c.get("category") == null ? "未分类" : String.valueOf(c.get("category"));
                cases.computeIfAbsent(r.getCaseId(), k -> new LinkedHashMap<>()).computeIfAbsent(mode, k -> new Tally()).add(r);
                modes.computeIfAbsent(mode, k -> new Tally()).add(r);
                categories.computeIfAbsent(category, k -> new LinkedHashMap<>()).computeIfAbsent(mode, k -> new Tally()).add(r);
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        cases.forEach((id, byMode) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("caseId", id);
            row.put("question", info.get(id).get("question"));
            row.put("category", info.get(id).get("category"));
            Map<String, Object> cells = new LinkedHashMap<>();
            byMode.forEach((mode, t) -> cells.put(mode, t.view()));
            row.put("modes", cells);
            rows.add(row);
        });
        Map<String, Object> summary = new LinkedHashMap<>();
        modes.forEach((mode, t) -> summary.put(mode, t.view()));
        Map<String, Object> byCategory = new LinkedHashMap<>();
        categories.forEach((name, byMode) -> {
            Map<String, Object> cells = new LinkedHashMap<>();
            byMode.forEach((mode, t) -> cells.put(mode, t.view()));
            byCategory.put(name, cells);
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("finished", finished);
        out.put("done", runs.stream().mapToInt(r -> r.getDone() == null ? 0 : r.getDone()).sum());
        out.put("total", runs.stream().mapToInt(r -> r.getTotal() == null ? 0 : r.getTotal()).sum());
        out.put("summary", summary);
        out.put("categories", byCategory);
        out.put("rows", rows);
        return out;
    }

    static String modeName(String mode) {
        if (Agent.KNOWLEDGE_VERIFIED.equals(mode)) {
            return "深度检索";
        }
        return Agent.KNOWLEDGE_AGENTIC.equals(mode) ? "模型自主检索" : "先检索后回答";
    }

    @SuppressWarnings("unchecked")
    static byte[] csv(Map<String, Object> report) {
        StringBuilder sb = new StringBuilder("\uFEFF问题,类别,方式,通过,次数,资料里有答案,平均耗时(ms),模型调用,token,停止原因,最后一次回答\n");
        for (Map<String, Object> row : (List<Map<String, Object>>) report.get("rows")) {
            ((Map<String, Map<String, Object>>) row.get("modes")).forEach((mode, t) -> sb
                    .append(cell(row.get("question"))).append(',').append(cell(row.get("category"))).append(',')
                    .append(cell(modeName(mode))).append(',').append(t.get("pass")).append(',').append(t.get("total")).append(',')
                    .append(cell(t.get("contextKnown").equals(0) ? "" : t.get("inContext") + "/" + t.get("contextKnown"))).append(',')
                    .append(t.get("avgLatencyMs") == null ? "" : t.get("avgLatencyMs")).append(',')
                    .append(t.get("modelCalls")).append(',').append(t.get("tokens")).append(',')
                    .append(cell(t.get("stopReason"))).append(',')
                    .append(cell(t.get("reply"))).append('\n'));
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String cell(Object v) {
        String t = v == null ? "" : String.valueOf(v).replace("\r", " ").replace("\n", " ");
        if (!t.isEmpty() && "=+-@".indexOf(t.charAt(0)) >= 0) {
            t = "'" + t;
        }
        return "\"" + t.replace("\"", "\"\"") + "\"";
    }
}