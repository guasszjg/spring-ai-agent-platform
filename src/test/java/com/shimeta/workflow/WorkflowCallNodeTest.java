package com.shimeta.workflow;

import com.shimeta.workflow.WorkflowDefinition.Edge;
import com.shimeta.workflow.WorkflowDefinition.Node;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 子流程和智能体节点 */
class WorkflowCallNodeTest {

    private final WorkflowExecutor executor = new WorkflowExecutor(new WorkflowValidator());

    private static WorkflowDefinition flow(String type, Map<String, Object> config) {
        return new WorkflowDefinition(1, List.of(
                new Node("start", WorkflowDefinition.START, Map.of()),
                new Node("call", type, config),
                new Node("reply", WorkflowDefinition.REPLY, Map.of("from", "call")),
                new Node("sorry", WorkflowDefinition.REPLY, Map.of("text", "稍后再试")),
                new Node("end", WorkflowDefinition.END, Map.of()),
                new Node("end2", WorkflowDefinition.END, Map.of())),
                List.of(new Edge("start", "next", "call"), new Edge("call", "ok", "reply"),
                        new Edge("call", "error", "sorry"), new Edge("reply", "next", "end"),
                        new Edge("sorry", "next", "end2")), Map.of());
    }

    private static WorkflowExecutor.Services services(WorkflowExecutor.Called result, StringBuilder seen) {
        return new WorkflowExecutor.Services() {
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
            public WorkflowExecutor.Called subflow(Node node, String message, Map<String, Object> inputs) {
                seen.append(message).append(inputs);
                return result;
            }

            @Override
            public WorkflowExecutor.Called agent(Node node, String message) {
                seen.append(message);
                return result;
            }
        };
    }

    @Test
    void subflowPassesMessageAndInputsAndRepliesWithImages() {
        StringBuilder seen = new StringBuilder();
        var result = executor.execute(flow(WorkflowDefinition.SUBFLOW,
                        Map.of("workflowId", "w2", "message", "查{{start.message}}", "args", Map.of("level", "金卡"))),
                "积分", Map.of(), services(new WorkflowExecutor.Called("好的", false, List.of("/uploads/a.png"), List.of(), 3, 4), seen), null);
        assertEquals("查积分{level=金卡}", seen.toString());
        assertEquals("好的", result.reply());
        assertEquals(List.of("/uploads/a.png"), result.images());
        assertEquals(3, result.promptTokens());
    }

    @Test
    void agentUsesTheQuestionWhenNoMessageAndTakesErrorExit() {
        StringBuilder seen = new StringBuilder();
        var result = executor.execute(flow(WorkflowDefinition.AGENT, Map.of("agentId", "a1")), "你好", Map.of(),
                services(WorkflowExecutor.Called.failure("没有权限"), seen), null);
        assertEquals("你好", seen.toString());
        assertEquals("稍后再试", result.reply());
    }

    @Test
    void targetIsRequired() {
        var issues = new WorkflowValidator().validate(flow(WorkflowDefinition.SUBFLOW, Map.of()));
        assertTrue(issues.stream().anyMatch(i -> "NO_WORKFLOW".equals(i.code())));
    }
}
