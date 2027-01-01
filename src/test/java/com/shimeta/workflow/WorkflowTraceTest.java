package com.shimeta.workflow;

import com.shimeta.trace.ChatTrace;
import com.shimeta.trace.ChatTraceContext;
import com.shimeta.trace.ChatTraceStep;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 试运行的调用链分析：每个节点记一步 */
class WorkflowTraceTest {

    private final WorkflowExecutor executor = new WorkflowExecutor(new WorkflowValidator());

    @AfterEach
    void clear() {
        ChatTraceContext.clear();
    }

    @Test
    void recordsEachNodeWithInputsAndPort() {
        ChatTraceContext context = ChatTraceContext.begin("wf", "试运行", null);
        context.traceWorkflowNodes();

        executor.execute(WorkflowExecutorTest.parse(WorkflowExecutorTest.SAMPLE), "你好", Map.of("demo", true));

        ChatTrace trace = context.snapshotOk(null, null, null, null, 0, 0, 0);
        List<ChatTraceStep> steps = trace.getSteps();
        assertThat(steps).extracting(s -> s.getDetail().get("nodeId"))
                .containsExactly("start", "route", "preview", "end");
        assertThat(steps).allMatch(s -> "NODE".equals(s.getStage()) && "ok".equals(s.getStatus())
                && s.getParentId() == null && s.getDurationMs() != null);
        assertThat(steps.get(1).getDetail().get("port")).isEqualTo("demo");
        assertThat(steps.get(1).getDetail().get("inputs").toString()).contains("start.inputs.demo=true");
    }

    @Test
    void recordsNothingUnlessSwitchedOn() {
        ChatTraceContext context = ChatTraceContext.begin("wf", "对话", null);

        executor.execute(WorkflowExecutorTest.parse(WorkflowExecutorTest.SAMPLE), "你好", Map.of());

        assertThat(context.snapshotOk(null, null, null, null, 0, 0, 0).getSteps()).isEmpty();
    }
}