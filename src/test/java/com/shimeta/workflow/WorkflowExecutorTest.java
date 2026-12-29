package com.shimeta.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
    private final WorkflowLabController controller = new WorkflowLabController(validator, executor);

    @AfterEach
    void clear() {
        CurrentActor.clear();
    }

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
    void comparisons() {
        assertThat(WorkflowExecutor.matches("gt", 10, "2")).isTrue();
        assertThat(WorkflowExecutor.matches("eq", 1, "1.0")).isTrue();
        assertThat(WorkflowExecutor.matches("lt", "abc", 2)).isFalse();
        assertThat(WorkflowExecutor.matches("eq", null, "")).isFalse();
        assertThat(WorkflowExecutor.matches("ne", null, "x")).isFalse();
        assertThat(WorkflowExecutor.matches("empty", null, null)).isTrue();
        assertThat(WorkflowExecutor.matches("contains", "消费10元", "10")).isTrue();
    }

    /** 走真实的请求 JSON 解析和响应序列化 */
    @Test
    void jsonRoundTripOverHttp() throws Exception {
        CurrentActor actor = mock(CurrentActor.class);
        when(actor.isSuperAdmin()).thenReturn(true);
        CurrentActor.set(actor);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        var json = org.springframework.http.MediaType.APPLICATION_JSON;

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/workflow-lab/draft")
                        .contentType(json).content("{\"revision\":0,\"definition\":" + SAMPLE + "}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        String draft = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/workflow-lab/draft"))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var saved = new ObjectMapper().readTree(draft).at("/data/definition");
        assertThat(saved).isEqualTo(new ObjectMapper().readTree(SAMPLE));

        String run = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/workflow-lab/run")
                        .contentType(json)
                        .content("{\"definition\":" + SAMPLE + ",\"message\":\"你好\",\"inputs\":{\"demo\":true}}"))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(new ObjectMapper().readTree(run).at("/data/reply").asText()).isEqualTo("演示模式已开启。");
    }

    /** 接口和执行器对同一张图选同一条分支；草稿可保存再读回，过期修订 409；非超管 403 */
    @Test
    void labEndpoints() {
        assertThat(controller.draft().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        CurrentActor actor = mock(CurrentActor.class);
        when(actor.isSuperAdmin()).thenReturn(true);
        CurrentActor.set(actor);

        WorkflowDefinition def = parse(SAMPLE);
        var saved = controller.save(new WorkflowLabController.SaveRequest(0L, def));
        assertThat(saved.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(controller.draft().getBody().getData().definition()).isEqualTo(def);
        assertThat(controller.save(new WorkflowLabController.SaveRequest(0L, def)).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);

        var run = controller.run(new WorkflowLabController.RunRequest(def, "你好", Map.of("demo", true)));
        assertThat(run.getBody().getData()).isEqualTo(executor.execute(def, "你好", Map.of("demo", true)));
    }
}
