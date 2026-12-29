package com.shimeta.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowExecutorTest {

    /** 计划文档 4.1 的最小流程 */
    static final String SAMPLE = """
            {"schemaVersion":1,
             "nodes":[
              {"id":"start","type":"START","config":{"inputs":[{"name":"demo","type":"boolean","required":false}]}},
              {"id":"route","type":"BRANCH","config":{"cases":[{"port":"demo","left":{"from":"start","field":"inputs.demo"},"op":"eq","right":true}]}},
              {"id":"preview","type":"REPLY","config":{"text":"演示模式已开启。"}},
              {"id":"normal","type":"REPLY","config":{"text":"欢迎使用。"}},
              {"id":"end","type":"END","config":{}}
             ],
             "edges":[
              {"from":"start","port":"next","to":"route"},
              {"from":"route","port":"demo","to":"preview"},
              {"from":"route","port":"default","to":"normal"},
              {"from":"preview","port":"next","to":"end"},
              {"from":"normal","port":"next","to":"end"}
             ],
             "layout":{"start":[0,120]}}
            """;

    private final WorkflowValidator validator = new WorkflowValidator();
    private final WorkflowExecutor executor = new WorkflowExecutor(validator);

    static WorkflowDefinition parse(String json) {
        try {
            return new ObjectMapper().readValue(json, WorkflowDefinition.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> codes(String json) {
        return validator.validate(parse(json)).stream().map(WorkflowValidator.Issue::code).toList();
    }

    private static List<String> ids(WorkflowExecutor.Result r) {
        return r.path().stream().map(WorkflowExecutor.Step::nodeId).toList();
    }

    @Test
    void choosesBranchByInput() {
        WorkflowExecutor.Result demo = executor.execute(parse(SAMPLE), "你好", Map.of("demo", true));
        assertThat(demo.reply()).isEqualTo("演示模式已开启。");
        assertThat(ids(demo)).containsExactly("start", "route", "preview", "end");

        for (Map<String, Object> inputs : List.of(Map.<String, Object>of(), Map.<String, Object>of("demo", false))) {
            WorkflowExecutor.Result normal = executor.execute(parse(SAMPLE), "你好", inputs);
            assertThat(normal.reply()).isEqualTo("欢迎使用。");
            assertThat(ids(normal)).containsExactly("start", "route", "normal", "end");
        }
    }

    @Test
    void rejectsWrongInputType() {
        assertThatThrownBy(() -> executor.execute(parse(SAMPLE), "你好", Map.of("demo", "true")))
                .hasMessageContaining("类型应为 boolean");
    }

    @Test
    void sampleIsValid() {
        assertThat(validator.validate(parse(SAMPLE))).isEmpty();
    }

    @Test
    void reportsBrokenGraphs() {
        assertThat(codes(SAMPLE.replace("{\"from\":\"route\",\"port\":\"default\",\"to\":\"normal\"},", "")))
                .contains("OPEN_PORT");
        assertThat(codes(SAMPLE.replace("{\"from\":\"preview\",\"port\":\"next\",\"to\":\"end\"}",
                "{\"from\":\"preview\",\"port\":\"next\",\"to\":\"route\"}"))).containsExactly("CYCLE");
        assertThat(codes(SAMPLE.replace("\"field\":\"inputs.demo\"", "\"field\":\"inputs.other\"")))
                .containsExactly("BAD_REFERENCE");
        assertThat(codes(SAMPLE.replace("\"to\":\"preview\"}", "\"to\":\"ghost\"}"))).contains("DANGLING");
        assertThat(codes(SAMPLE.replace("\"to\":\"preview\"}", "\"to\":\"end\"}")
                .replace("{\"from\":\"preview\",\"port\":\"next\",\"to\":\"end\"}",
                        "{\"from\":\"preview\",\"port\":\"next\",\"to\":\"normal\"}")))
                .containsExactly("UNREACHABLE");
        assertThat(codes(SAMPLE.replace("\"to\":\"preview\"}", "\"to\":\"end\"}")
                .replace("{\"id\":\"preview\",\"type\":\"REPLY\",\"config\":{\"text\":\"演示模式已开启。\"}},", "")
                .replace("{\"from\":\"preview\",\"port\":\"next\",\"to\":\"end\"},", "")))
                .containsExactly("END_WITHOUT_REPLY");
        assertThat(codes(SAMPLE.replace("\"schemaVersion\":1", "\"schemaVersion\":2"))).containsExactly("SCHEMA");
        assertThat(codes(SAMPLE.replace("\"type\":\"END\"", "\"type\":\"SCRIPT\""))).contains("UNKNOWN_TYPE", "NO_END");
    }

    @Test
    void runsSingleNodeOfUnfinishedGraph() {
        // 整张图还没连完，也能单独试一个节点
        String draft = """
                {"schemaVersion":1,"nodes":[
                 {"id":"start","type":"START","config":{"inputs":[]}},
                 {"id":"t","type":"TEMPLATE","config":{"text":"问：{{start.message}} 答：{{faq.answer}}"}},
                 {"id":"r","type":"REPLY","config":{"from":"faq"}},
                 {"id":"route","type":"BRANCH","config":{"cases":[{"port":"yes","left":{"from":"start","field":"message"},"op":"contains","right":"停车"}]}},
                 {"id":"model","type":"LLM","config":{"prompt":""}}],
                "edges":[]}
                """;
        WorkflowExecutor.NodeRun template = executor.runNode(parse(draft), "t", "几点开门", Map.of(),
                Map.of("faq.answer", "十点"), null);
        assertThat(template.outputs()).containsEntry("text", "问：几点开门 答：十点");
        assertThat(template.step().nodeId()).isEqualTo("t");

        assertThat(executor.runNode(parse(draft), "r", "x", null, Map.of("faq.answer", "十点"), null).reply())
                .isEqualTo("十点");
        assertThat(executor.runNode(parse(draft), "route", "停车费", null, null, null).step().port()).isEqualTo("yes");
        assertThatThrownBy(() -> executor.runNode(parse(draft), "model", "x", null, null, null))
                .hasMessageContaining("测试智能体");
        assertThatThrownBy(() -> executor.runNode(parse(draft), "ghost", "x", null, null, null))
                .hasMessageContaining("没有这个节点");
    }

    @Test
    void comparisons() {
        assertThat(WorkflowExecutor.matches("gt", 10, "2")).isTrue();
        assertThat(WorkflowExecutor.matches("eq", 1, "1.0")).isTrue();
        assertThat(WorkflowExecutor.matches("lt", "abc", 2)).isFalse();
        assertThat(WorkflowExecutor.matches("eq", null, "")).isFalse();
        assertThat(WorkflowExecutor.matches("ne", null, "x")).isFalse();
        assertThat(WorkflowExecutor.matches("empty", null, null)).isTrue();
        assertThat(WorkflowExecutor.matches("contains", "消费10元", "10")).isTrue();
    }
}
