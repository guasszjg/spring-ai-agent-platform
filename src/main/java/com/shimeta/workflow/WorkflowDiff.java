package com.shimeta.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 两份流程逐个节点比较。只挪位置不算改动。 */
public final class WorkflowDiff {

    /** 这些字段只说改没改，不给内容（可能带密钥） */
    private static final Set<String> SECRET = Set.of("webhook", "headers");

    public record Field(String key, Object before, Object after) {
    }

    public record NodeChange(String id, String type, List<Field> fields) {
    }

    public record NodeRef(String id, String type) {
    }

    public record Result(List<NodeRef> added, List<NodeRef> removed, List<NodeChange> changed,
                         List<WorkflowDefinition.Edge> edgesAdded, List<WorkflowDefinition.Edge> edgesRemoved) {
    }

    private WorkflowDiff() {
    }

    public static Result compare(WorkflowDefinition from, WorkflowDefinition to) {
        Map<String, WorkflowDefinition.Node> before = byId(from);
        Map<String, WorkflowDefinition.Node> after = byId(to);
        List<NodeRef> added = new ArrayList<>();
        List<NodeRef> removed = new ArrayList<>();
        List<NodeChange> changed = new ArrayList<>();
        after.forEach((id, node) -> {
            WorkflowDefinition.Node old = before.get(id);
            if (old == null || !old.type().equals(node.type())) {
                added.add(new NodeRef(id, node.type()));
                return;
            }
            Set<String> keys = new LinkedHashSet<>(old.config().keySet());
            keys.addAll(node.config().keySet());
            List<Field> fields = keys.stream()
                    .filter(k -> !Objects.equals(old.config().get(k), node.config().get(k)))
                    .map(k -> SECRET.contains(k) ? new Field(k, "（不显示）", "（已改）")
                            : new Field(k, old.config().get(k), node.config().get(k)))
                    .toList();
            if (!fields.isEmpty()) {
                changed.add(new NodeChange(id, node.type(), fields));
            }
        });
        before.forEach((id, node) -> {
            WorkflowDefinition.Node now = after.get(id);
            if (now == null || !now.type().equals(node.type())) {
                removed.add(new NodeRef(id, node.type()));
            }
        });
        List<WorkflowDefinition.Edge> edgesAdded = to.edges().stream().filter(e -> !from.edges().contains(e)).toList();
        List<WorkflowDefinition.Edge> edgesRemoved = from.edges().stream().filter(e -> !to.edges().contains(e)).toList();
        return new Result(added, removed, changed, edgesAdded, edgesRemoved);
    }

    private static Map<String, WorkflowDefinition.Node> byId(WorkflowDefinition def) {
        Map<String, WorkflowDefinition.Node> map = new LinkedHashMap<>();
        def.nodes().forEach(n -> map.put(n.id(), n));
        return map;
    }
}
