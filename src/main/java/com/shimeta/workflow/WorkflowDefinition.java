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
    public static final String FAQ = "FAQ";
    public static final String RETRIEVE = "RETRIEVE";
    public static final String LLM = "LLM";
    public static final String TEMPLATE = "TEMPLATE";
    public static final String CLASSIFY = "CLASSIFY";
    public static final String TOOL = "TOOL";
    public static final String NAVIGATE = "NAVIGATE";
    /** 问路节点的方式：GO 按问题找目的地；SELECT 从上一轮的候选里选 */
    public static final String NAV_GO = "GO";
    public static final String NAV_SELECT = "SELECT";

    /** 模板里的变量引用：{{节点ID.字段}} */
    public static final java.util.regex.Pattern REFERENCE =
            java.util.regex.Pattern.compile("\\{\\{\\s*([A-Za-z0-9_-]{1,40})\\.([A-Za-z0-9_.-]{1,60})\\s*}}");

    public WorkflowDefinition {
        nodes = nodes == null ? List.of() : nodes;
        edges = edges == null ? List.of() : edges;
        layout = layout == null ? Map.of() : layout;
    }
}
