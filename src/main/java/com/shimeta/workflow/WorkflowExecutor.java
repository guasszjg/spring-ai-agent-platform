package com.shimeta.workflow;

import com.shimeta.workflow.WorkflowDefinition.Edge;
import com.shimeta.workflow.WorkflowDefinition.Node;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按图执行一轮：从开始节点走一条路径到结束节点。执行前必须通过校验。
 * 运行状态按请求创建，本类不保存任何请求数据。
 */
@Component
public class WorkflowExecutor {

    static final int MAX_MESSAGE = 4000;

    /** 走过的一步：port 为离开时用的出口，结束节点为空 */
    public record Step(String nodeId, String type, String port, String detail) {
    }

    public record Result(String reply, List<Step> path) {
    }

    private final WorkflowValidator validator;

    public WorkflowExecutor(WorkflowValidator validator) {
        this.validator = validator;
    }

    /** @throws IllegalArgumentException 图不合法或输入不符合声明 */
    public Result execute(WorkflowDefinition def, String message, Map<String, Object> inputs) {
        List<WorkflowValidator.Issue> issues = validator.validate(def);
        if (!issues.isEmpty()) {
            throw new IllegalArgumentException(issues.get(0).message());
        }
        if (message == null || message.isBlank() || message.length() > MAX_MESSAGE) {
            throw new IllegalArgumentException("问题不能为空，最多 " + MAX_MESSAGE + " 字");
        }
        Map<String, Node> nodes = new LinkedHashMap<>();
        def.nodes().forEach(n -> nodes.put(n.id(), n));
        Map<String, Map<String, String>> out = new HashMap<>();
        for (Edge e : def.edges()) {
            out.computeIfAbsent(e.from(), k -> new HashMap<>()).put(e.port(), e.to());
        }
        Node current = nodes.values().stream().filter(n -> WorkflowDefinition.START.equals(n.type()))
                .findFirst().orElseThrow();
        Map<String, Object> variables = startVariables(current, message, inputs);

        List<Step> path = new ArrayList<>();
        String reply = null;
        // 校验保证无环，节点数就是步数上限
        for (int i = 0; i < nodes.size(); i++) {
            String port = "next";
            String detail = null;
            switch (current.type()) {
                case WorkflowDefinition.BRANCH -> {
                    port = "default";
                    detail = "走默认出口";
                    for (Map<?, ?> c : WorkflowValidator.cases(current)) {
                        Map<?, ?> ref = (Map<?, ?>) c.get("left");
                        Object left = variables.get(String.valueOf(ref.get("field")));
                        if (matches(String.valueOf(c.get("op")), left, c.get("right"))) {
                            port = String.valueOf(c.get("port"));
                            detail = "条件成立：" + ref.get("field") + " " + c.get("op")
                                    + (c.get("right") == null ? "" : " " + c.get("right"));
                            break;
                        }
                    }
                }
                case WorkflowDefinition.REPLY -> reply = String.valueOf(current.config().get("text"));
                case WorkflowDefinition.END -> {
                    path.add(new Step(current.id(), current.type(), null, null));
                    return new Result(reply, path);
                }
                default -> {
                }
            }
            path.add(new Step(current.id(), current.type(), port, detail));
            current = nodes.get(out.get(current.id()).get(port));
        }
        throw new IllegalStateException("流程没有走到结束节点");
    }

    private Map<String, Object> startVariables(Node start, String message, Map<String, Object> inputs) {
        Map<String, Object> variables = new HashMap<>();
        variables.put("message", message);
        Map<String, Object> given = inputs == null ? Map.of() : inputs;
        List<?> declared = start.config().get("inputs") instanceof List<?> l ? l : List.of();
        for (Object o : declared) {
            Map<?, ?> m = (Map<?, ?>) o;
            String name = String.valueOf(m.get("name"));
            String type = m.get("type") == null ? "string" : String.valueOf(m.get("type"));
            Object value = given.get(name);
            if (value == null) {
                if (Boolean.TRUE.equals(m.get("required"))) {
                    throw new IllegalArgumentException("缺少必填变量：" + name);
                }
                continue;
            }
            boolean ok = switch (type) {
                case "boolean" -> value instanceof Boolean;
                case "number" -> value instanceof Number;
                default -> value instanceof String;
            };
            if (!ok) {
                throw new IllegalArgumentException("变量 " + name + " 的类型应为 " + type);
            }
            variables.put("inputs." + name, value);
        }
        return variables;
    }

    /** 变量缺失时普通比较一律不成立，只有 empty 成立 */
    static boolean matches(String op, Object left, Object right) {
        boolean empty = left == null || left instanceof String s && s.isBlank();
        if ("empty".equals(op)) {
            return empty;
        }
        if ("notEmpty".equals(op)) {
            return !empty;
        }
        if (left == null || right == null) {
            return false;
        }
        return switch (op) {
            case "eq" -> same(left, right);
            case "ne" -> !same(left, right);
            case "contains" -> String.valueOf(left).contains(String.valueOf(right));
            case "gt", "lt" -> {
                BigDecimal a = number(left);
                BigDecimal b = number(right);
                yield a != null && b != null && ("gt".equals(op) ? a.compareTo(b) > 0 : a.compareTo(b) < 0);
            }
            default -> false;
        };
    }

    private static boolean same(Object left, Object right) {
        if (left instanceof Number) {
            BigDecimal a = number(left);
            BigDecimal b = number(right);
            return a != null && b != null && a.compareTo(b) == 0;
        }
        if (left instanceof Boolean) {
            return String.valueOf(left).equals(String.valueOf(right).trim());
        }
        return String.valueOf(left).equals(String.valueOf(right));
    }

    private static BigDecimal number(Object value) {
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
