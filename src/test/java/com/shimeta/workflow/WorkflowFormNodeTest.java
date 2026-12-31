package com.shimeta.workflow;

import com.shimeta.workflow.WorkflowDefinition.Edge;
import com.shimeta.workflow.WorkflowDefinition.Node;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 表单节点 */
class WorkflowFormNodeTest {

    private static final List<Map<String, Object>> FIELDS = List.of(
            Map.of("name", "who", "label", "姓名", "kind", "text"),
            Map.of("name", "phone", "label", "电话", "kind", "phone"),
            Map.of("name", "floor", "label", "楼层", "kind", "choice", "choices", "一楼,二楼"));

    private final WorkflowExecutor executor = new WorkflowExecutor(new WorkflowValidator());

    private static final WorkflowDefinition FLOW = new WorkflowDefinition(1, List.of(
            new Node("start", WorkflowDefinition.START, Map.of()),
            new Node("form", WorkflowDefinition.FORM, Map.of("text", "请留个信息", "fields", FIELDS)),
            new Node("ok", WorkflowDefinition.REPLY, Map.of("text", "{{form.data.who}}/{{form.data.phone}}/{{form.data.floor}}")),
            new Node("no", WorkflowDefinition.REPLY, Map.of("text", "好的，取消了")),
            new Node("end", WorkflowDefinition.END, Map.of()),
            new Node("end2", WorkflowDefinition.END, Map.of())),
            List.of(new Edge("start", "next", "form"), new Edge("form", "done", "ok"), new Edge("form", "cancel", "no"),
                    new Edge("ok", "next", "end"), new Edge("no", "next", "end2")), Map.of());

    private static Node node() {
        return FLOW.nodes().get(1);
    }

    @Test
    void asksThenFillsInTwoTurns() {
        var first = executor.execute(FLOW, "我要报修", Map.of());
        assertNotNull(first.pause());
        assertEquals(3, first.fields().size());
        assertTrue(first.reply().contains("姓名") && first.reply().contains("一楼"));

        var partial = WorkflowExecutor.fill(node(), first.pause().variables(), "电话：13800138000");
        assertNull(partial.port());
        assertTrue(partial.reply().contains("姓名") && !partial.reply().contains("还差：电话"));

        var full = WorkflowExecutor.fill(node(), partial.variables(), "张三，2");
        assertEquals("done", full.port());
        var result = executor.resume(FLOW, "我要报修", Map.of(), null, null,
                new WorkflowExecutor.Resume("form", full.port(), full.variables()));
        assertEquals("张三/13800138000/二楼", result.reply());
    }

    @Test
    void cancelAndUnrelatedAndBadValue() {
        var vars = executor.execute(FLOW, "报修", Map.of()).pause().variables();
        assertEquals("cancel", WorkflowExecutor.fill(node(), vars, "取消").port());
        // 什么都没认出来，当新问题处理
        assertNull(WorkflowExecutor.fill(node(), vars, "停车多少钱？怎么收费，节假日呢，会员呢"));
        assertTrue(WorkflowExecutor.fill(node(), vars, "电话：abc").reply().contains("格式不对"));
    }

    @Test
    void fieldsAreChecked() {
        var bad = new WorkflowDefinition(1, List.of(new Node("start", WorkflowDefinition.START, Map.of()),
                new Node("form", WorkflowDefinition.FORM, Map.of("text", "x", "fields", List.of()))), List.of(), Map.of());
        assertTrue(new WorkflowValidator().validate(bad).stream().anyMatch(i -> "NO_FIELD".equals(i.code())));
    }
}
