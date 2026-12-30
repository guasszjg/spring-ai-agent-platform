package com.shimeta.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.OutboundUrlValidator;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkflowW10Test {

    private final WorkflowValidator validator = new WorkflowValidator();
    private final WorkflowExecutor executor = new WorkflowExecutor(validator);

    private static WorkflowDefinition flow() throws Exception {
        return new ObjectMapper().readValue("""
                {"schemaVersion":1,"nodes":[
                {"id":"start","type":"START","config":{}},
                {"id":"api","type":"HTTP","config":{"method":"GET","url":"{{env.BASE}}/shops?q={{start.message}}","retry":2}},
                {"id":"each","type":"LOOP","config":{"list":{"from":"api","field":"data.shops"},"action":"http","url":"https://x.test/{{item.id}}","parallel":true}},
                {"id":"calc","type":"TRANSFORM","config":{"outputs":[{"name":"names","expression":"#join({{api.data.names}}, '、')"},{"name":"count","expression":"{{each.data.size}} * 10"}]}},
                {"id":"reply","type":"REPLY","config":{"text":"{{calc.data.names}} 共{{calc.data.count}} {{env.BASE}}"}},
                {"id":"down","type":"REPLY","config":{"text":"出错"}},
                {"id":"end","type":"END","config":{}}],
                "edges":[{"from":"start","port":"next","to":"api"},{"from":"api","port":"ok","to":"each"},{"from":"api","port":"error","to":"down"},
                {"from":"each","port":"ok","to":"calc"},{"from":"each","port":"error","to":"down"},
                {"from":"calc","port":"next","to":"reply"},{"from":"calc","port":"error","to":"down"},
                {"from":"reply","port":"next","to":"end"},{"from":"down","port":"next","to":"end"}],"layout":{}}""", WorkflowDefinition.class);
    }

    @Test
    void httpRetriesThenLoopsAndTransforms() throws Exception {
        assertThat(validator.validate(flow())).isEmpty();
        AtomicInteger calls = new AtomicInteger();
        WorkflowExecutor.Services services = new WorkflowExecutor.Services() {
            public WorkflowExecutor.FaqResult faq(String q) { return null; }
            public WorkflowExecutor.Retrieved retrieve(String q) { return null; }
            public WorkflowExecutor.Generation generate(WorkflowExecutor.LlmCall c) { return null; }
            public Map<String, String> env() { return Map.of("BASE", "https://api.test"); }
            public WorkflowExecutor.ToolResult http(WorkflowDefinition.Node node, Map<String, Object> variables) {
                if ("api".equals(node.id())) {
                    if (calls.incrementAndGet() < 3) {
                        return new WorkflowExecutor.ToolResult("HTTP 500", true);
                    }
                    return new WorkflowExecutor.ToolResult("{}", false, Map.of("shops", List.of(Map.of("id", 1), Map.of("id", 2)),
                            "names", List.of("甲", "乙")));
                }
                return new WorkflowExecutor.ToolResult("店" + variables.get("item.id"), false);
            }
        };
        var result = executor.execute(flow(), "火锅", null, services, null);
        assertThat(calls.get()).isEqualTo(3);
        assertThat(result.reply()).isEqualTo("甲、乙 共20 https://api.test");
    }

    @Test
    void urlEncodesUserValuesAndEscapesJsonBody() {
        var env = new WorkflowEnvService.Env(Map.of("BASE", "https://a.test/x"), Map.of("KEY", "s\"k"));
        Map<String, Object> variables = new HashMap<>(Map.of("start.message", "a&b=1 2"));
        assertThat(WorkflowHttp.render("{{env.BASE}}?q={{start.message}}", variables, env,
                v -> java.net.URLEncoder.encode(v, java.nio.charset.StandardCharsets.UTF_8)))
                .isEqualTo("https://a.test/x?q=a%26b%3D1+2");
        WorkflowHttp http = new WorkflowHttp(new OutboundUrlValidator(false));
        assertThatThrownBy(() -> http.call(Map.of("url", "http://127.0.0.1:8080/x"), variables, env))
                .hasMessageContaining("内网");
        assertThatThrownBy(() -> http.call(Map.of("url", "http://169.254.169.254/latest"), variables, env))
                .hasMessageContaining("内网");
    }

    @Test
    void expressionsCannotReachJavaTypes() {
        assertThat(SafeExpressions.evaluate("#upper({{a.b}})", p -> "xy")).isEqualTo("XY");
        assertThat(SafeExpressions.evaluate("#sum({{a.b}}) > 5", p -> List.of("2", "4"))).isEqualTo(true);
        for (String bad : List.of("T(java.lang.Runtime).getRuntime()", "new java.io.File('/x')", "''.class",
                "{{a.b}}.getClass()", "@bean", "'a' matches '(a+)+'", "#v0.toString()")) {
            assertThatThrownBy(() -> SafeExpressions.evaluate(bad, p -> "x")).as(bad).isInstanceOf(RuntimeException.class);
        }
    }
}