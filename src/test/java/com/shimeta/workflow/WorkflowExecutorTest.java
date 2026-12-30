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
    void toolDataDrivesBranch() {
        WorkflowDefinition def = parse("""
                {"schemaVersion":1,"nodes":[
                 {"id":"start","type":"START","config":{"inputs":[]}},
                 {"id":"car","type":"TOOL","config":{"tool":"park","args":{"plate":"{{start.message}}","empty":""}}},
                 {"id":"b","type":"BRANCH","config":{"cases":[{"port":"owe","left":{"from":"car","field":"data.bill.fee"},"op":"gt","right":0}]}},
                 {"id":"pay","type":"REPLY","config":{"text":"要付 {{car.data.bill.fee}} 元，共 {{car.data.items.size}} 条"}},
                 {"id":"free","type":"REPLY","config":{"text":"不用付"}},
                 {"id":"down","type":"REPLY","config":{"text":"出错了"}},
                 {"id":"end","type":"END","config":{}}],
                "edges":[
                 {"from":"start","port":"next","to":"car"},
                 {"from":"car","port":"ok","to":"b"},
                 {"from":"car","port":"error","to":"down"},
                 {"from":"b","port":"owe","to":"pay"},
                 {"from":"b","port":"default","to":"free"},
                 {"from":"pay","port":"next","to":"end"},
                 {"from":"free","port":"next","to":"end"},
                 {"from":"down","port":"next","to":"end"}]}
                """);
        assertThat(validator.validate(def)).isEmpty();
        Map<String, Object> seen = new java.util.HashMap<>();
        WorkflowExecutor.Services services = new WorkflowExecutor.Services() {
            @Override
            public WorkflowExecutor.FaqResult faq(String query) {
                return null;
            }

            @Override
            public WorkflowExecutor.Retrieved retrieve(String query) {
                return null;
            }

            @Override
            public WorkflowExecutor.Generation generate(WorkflowExecutor.LlmCall call) {
                return null;
            }

            @Override
            public WorkflowExecutor.ToolResult tool(String function, Map<String, Object> arguments) {
                seen.putAll(arguments);
                return new WorkflowExecutor.ToolResult("{}", false,
                        Map.of("bill", Map.of("fee", 12), "items", List.of("a", "b")));
            }
        };
        assertThat(executor.execute(def, "京A12345", Map.of(), services, null).reply()).isEqualTo("要付 12 元，共 2 条");
        assertThat(seen).containsOnlyKeys("plate");
    }

    @Test
    void extractRememberAndListAcrossTurns() {
        WorkflowDefinition def = parse("""
                {"schemaVersion":1,"nodes":[
                 {"id":"start","type":"START","config":{"inputs":[]}},
                 {"id":"has","type":"BRANCH","config":{"cases":[{"port":"yes","left":{"from":"session","field":"cars.size"},"op":"gt","right":0}]}},
                 {"id":"pick","type":"EXTRACT","config":{"fields":[{"name":"n","kind":"choice"}]}},
                 {"id":"chosen","type":"REPLY","config":{"text":"第 {{pick.data.n}} 个，下标 {{pick.data.n_index}}，共 {{session.cars.size}}"}},
                 {"id":"find","type":"TOOL","config":{"tool":"park","args":{}}},
                 {"id":"keep","type":"SET","config":{"name":"cars","action":"set","value":"{{find.data.list}}"}},
                 {"id":"show","type":"TEMPLATE","config":{"text":"{{#each session.cars}}{{index}}.{{item.plate}};{{/each}}选哪辆"}},
                 {"id":"ask","type":"REPLY","config":{"from":"show"}},
                 {"id":"down","type":"REPLY","config":{"text":"出错了"}},
                 {"id":"end","type":"END","config":{}}],
                "edges":[
                 {"from":"start","port":"next","to":"has"},
                 {"from":"has","port":"yes","to":"pick"},
                 {"from":"has","port":"default","to":"find"},
                 {"from":"pick","port":"found","to":"chosen"},
                 {"from":"pick","port":"missing","to":"find"},
                 {"from":"pick","port":"error","to":"down"},
                 {"from":"find","port":"ok","to":"keep"},
                 {"from":"find","port":"error","to":"down"},
                 {"from":"keep","port":"next","to":"show"},
                 {"from":"show","port":"next","to":"ask"},
                 {"from":"chosen","port":"next","to":"end"},
                 {"from":"ask","port":"next","to":"end"},
                 {"from":"down","port":"next","to":"end"}]}
                """);
        assertThat(validator.validate(def)).isEmpty();
        WorkflowSessions sessions = new WorkflowSessions();
        WorkflowExecutor.Services services = new WorkflowExecutor.Services() {
            @Override
            public WorkflowExecutor.FaqResult faq(String query) {
                return null;
            }

            @Override
            public WorkflowExecutor.Retrieved retrieve(String query) {
                return null;
            }

            @Override
            public WorkflowExecutor.Generation generate(WorkflowExecutor.LlmCall call) {
                return null;
            }

            @Override
            public WorkflowExecutor.ToolResult tool(String function, Map<String, Object> arguments) {
                return new WorkflowExecutor.ToolResult("ok", false,
                        Map.of("list", List.of(Map.of("plate", "京A1"), Map.of("plate", "京B2"))));
            }

            @Override
            public Map<String, Object> session() {
                return sessions.read("k");
            }

            @Override
            public void remember(String name, Object value, int minutes) {
                sessions.write("k", name, value, minutes);
            }
        };
        assertThat(executor.execute(def, "查车", Map.of(), services, null).reply()).isEqualTo("1.京A1;2.京B2;选哪辆");
        assertThat(executor.execute(def, "第二个", Map.of(), services, null).reply()).isEqualTo("第 2 个，下标 1，共 2");
    }

    @Test
    void extractors() {
        assertThat(Extractors.extract("phone", "我手机13812345678哦")).isEqualTo("13812345678");
        assertThat(Extractors.extract("plate", "车牌京 a·12345")).isEqualTo("京A12345");
        assertThat(Extractors.extract("number", "消费一百二十三元")).isEqualTo(123L);
        assertThat(Extractors.extract("number", "10元")).isEqualTo(10L);
        assertThat(Extractors.extract("date", "2026年1月5日到")).isEqualTo("2026-01-05");
        assertThat(Extractors.extract("phone", "没有号码")).isNull();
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
