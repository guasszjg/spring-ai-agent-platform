package com.shimeta.workflow;

import java.util.List;
import java.util.Map;

/** 工作流图定义（schemaVersion 1）。坐标 layout 只影响展示，不参与执行。 */
public record WorkflowDefinition(Integer schemaVersion, List<Node> nodes, List<Edge> edges,
                                 Map<String, List<Number>> layout) {

    public record Node(String id, String type, Map<String, Object> config) {
        public Node {
            config = config == null ? Map.of() : config;
        }
    }

    public record Edge(String from, String port, String to) {
    }

    public static final String START = "START";
    public static final String BRANCH = "BRANCH";
    public static final String REPLY = "REPLY";
    public static final String END = "END";

    public WorkflowDefinition {
        nodes = nodes == null ? List.of() : nodes;
        edges = edges == null ? List.of() : edges;
        layout = layout == null ? Map.of() : layout;
    }
}
