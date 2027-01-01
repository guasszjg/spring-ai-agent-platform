package com.shimeta.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.AgentQaResult;
import com.shimeta.model.AgentQaRun;
import com.shimeta.service.entity.EntityParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** v4.0 步骤 01：合成题库够不够、判分规则、基线汇总 */
class AgentQaBaselineTest {

    private static final Path ROOT = Path.of("src/test/resources/deep-retrieval");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static String docs(String set) throws IOException {
        try (Stream<Path> files = Files.list(ROOT.resolve(set).resolve("docs"))) {
            return files.map(p -> {
                try {
                    return Files.readString(p);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).collect(Collectors.joining("\n"));
        }
    }

    @Test
    void eachSyntheticSetHasEnoughQuestionsOfEveryKind() throws IOException {
        for (String set : List.of("mall", "device", "policy")) {
            JsonNode list = JSON.readTree(ROOT.resolve(set).resolve("questions.json").toFile()).path("questions");
            assertThat(list.size()).isGreaterThanOrEqualTo(30);
            Map<String, Integer> kinds = new LinkedHashMap<>();
            int tuning = 0;
            String text = docs(set);
            for (JsonNode q : list) {
                kinds.merge(q.path("category").asText(), 1, Integer::sum);
                tuning += q.path("group").asText().endsWith("调参") ? 1 : 0;
                // 期望条目要在资料里
                for (JsonNode id : q.path("expectedIds")) {
                    assertThat(text).as(set + "：" + q.path("question").asText()).contains(id.asText());
                }
            }
            assertThat(kinds.keySet()).containsExactlyInAnyOrderElementsOf(AgentQaEvalService.CATEGORIES);
            assertThat(kinds.values()).allMatch(n -> n >= 5);
            assertThat(tuning * 1.0 / list.size()).isBetween(0.15, 0.25);
            assertThat(EntityParser.parse(text)).as(set + " 能整理出结构化条目").isNotEmpty();
        }
        assertThat(JSON.readTree(ROOT.resolve("replay208/questions.json").toFile()).path("questions").size()).isEqualTo(66);
    }

    private static AgentQaResult result(String caseId, String status, boolean inContext) {
        AgentQaResult r = new AgentQaResult();
        r.setCaseId(caseId);
        r.setStatus(status);
        r.setCaseJson("{\"question\":\"问\",\"category\":\"SIMPLE\"}");
        r.setInContext(inContext);
        r.setModelCalls(1);
        r.setLatencyMs(100L);
        r.setReply("=答");
        return r;
    }

    private static AgentQaRun run(String id, String mode) {
        AgentQaRun r = new AgentQaRun();
        r.setId(id);
        r.setKnowledgeMode(mode);
        r.setStatus(AgentQaRun.DONE);
        r.setDone(1);
        r.setTotal(1);
        return r;
    }

    @Test
    @SuppressWarnings("unchecked")
    void reportCountsPassesPerModeAcrossRepeats() {
        Map<String, Object> report = AgentQaBaseline.report(
                List.of(run("a", "PRE_RETRIEVE"), run("b", "PRE_RETRIEVE")),
                Map.of("a", List.of(result("c1", AgentQaResult.PASS, true)),
                        "b", List.of(result("c1", AgentQaResult.FAIL, false))));
        Map<String, Object> mode = ((Map<String, Map<String, Object>>) report.get("summary")).get("PRE_RETRIEVE");
        assertThat(mode.get("pass")).isEqualTo(1);
        assertThat(mode.get("total")).isEqualTo(2);
        assertThat(mode.get("inContext")).isEqualTo(1);
        assertThat(mode.get("modelCalls")).isEqualTo(2L);
        assertThat(report.get("finished")).isEqualTo(true);
        // 以 = 开头的回答导出时不能当公式
        assertThat(new String(AgentQaBaseline.csv(report), java.nio.charset.StandardCharsets.UTF_8))
                .contains("先检索后回答").contains("'=答");
    }

    @Test
    void probeJsonMustBeExact() {
        assertThat(LlmGatewayService.validProbeJson("{\"count\":3,\"tags\":[\"甲\",\"乙\"],\"done\":true}", 3)).isTrue();
        assertThat(LlmGatewayService.validProbeJson("```json\n{\"count\":3}\n```", 3)).isFalse();
        assertThat(LlmGatewayService.validProbeJson("{\"count\":2,\"tags\":[\"甲\",\"乙\"],\"done\":true}", 3)).isFalse();
    }
}