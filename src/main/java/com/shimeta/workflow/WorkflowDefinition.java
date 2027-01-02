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
    /** 深度检索（专业版）：只产出证据和事实，不调回答模型 */
    public static final String DEEP_RETRIEVE = "DEEP_RETRIEVE";
    public static final String LLM = "LLM";
    public static final String TEMPLATE = "TEMPLATE";
    public static final String CLASSIFY = "CLASSIFY";
    public static final String TOOL = "TOOL";
    public static final String EXTRACT = "EXTRACT";
    public static final String SET = "SET";
    /** 给用户选项，本轮结束，下一句话按选的那项继续 */
    public static final String OPTIONS = "OPTIONS";
    public static final String HANDOFF = "HANDOFF";
    /** 结合历史把问题补全，下游都用补全后的问题 */
    public static final String REWRITE = "REWRITE";
    public static final String ENTITY = "ENTITY";
    public static final String HTTP = "HTTP";
    /** 用表达式整理数据 */
    public static final String TRANSFORM = "TRANSFORM";
    /** 对列表逐项发请求或调工具 */
    public static final String LOOP = "LOOP";
    /** 调用另一个已上线的工作流 */
    public static final String SUBFLOW = "SUBFLOW";
    /** 调用一个现有智能体 */
    public static final String AGENT = "AGENT";
    /** 一次问几个字段，填齐了往下走 */
    public static final String FORM = "FORM";
    /** 环境变量引用前缀 {{env.名字}} 和循环里的当前项 {{item.字段}}，节点 ID 不能叫这两个 */
    public static final String ENV = "env";
    /** 会话变量的引用前缀：{{session.名字}}，节点 ID 不能叫这个 */
    public static final String SESSION = "session";

    /** 模板里的变量引用：{{节点ID.字段}} */
    public static final java.util.regex.Pattern REFERENCE =
            java.util.regex.Pattern.compile("\\{\\{\\s*([A-Za-z0-9_-]{1,40})\\.([A-Za-z0-9_.-]{1,60})\\s*}}");

    /** 列表展开：{{#each 节点.字段}}…{{item.name}}…{{/each}} */
    public static final java.util.regex.Pattern EACH = java.util.regex.Pattern.compile(
            "\\{\\{#each\\s+([A-Za-z0-9_-]{1,40})\\.([A-Za-z0-9_.-]{1,60})\\s*}}([\\s\\S]*?)\\{\\{/each}}");
    public static final java.util.regex.Pattern ITEM =
            java.util.regex.Pattern.compile("\\{\\{\\s*(index|item)((?:\\.[A-Za-z0-9_-]{1,40})*)\\s*}}");

    public WorkflowDefinition {
        nodes = nodes == null ? List.of() : nodes;
        edges = edges == null ? List.of() : edges;
        layout = layout == null ? Map.of() : layout;
    }
}
