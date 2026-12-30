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
import java.util.function.Consumer;
import java.util.regex.Matcher;

/**
 * 按图执行一轮：从开始节点走一条路径到结束节点。执行前必须通过校验。
 * 运行状态按请求创建，本类不保存任何请求数据；要访问 FAQ、知识库和模型的节点通过 {@link Services} 调用。
 */
@Component
public class WorkflowExecutor {

    static final int MAX_MESSAGE = 4000;
    static final int MAX_LLM_CALLS = 3;
    static final long DEADLINE_MS = 60_000;

    /** 走过的一步：port 为离开时用的出口，结束节点为空 */
    public record Step(String nodeId, String type, String port, String detail, long ms) {
        public Step(String nodeId, String type, String port, String detail) {
            this(nodeId, type, port, detail, 0);
        }
    }

    public record FaqAnswer(String answer, List<String> images, List<String> videos, String faqId, String detail) {
    }

    /** FAQ 节点结果：answer 为空表示没命中 */
    public record FaqResult(FaqAnswer answer, String missReason) {
    }

    public record Retrieved(String text, List<String> images, List<String> videos) {
    }

    public record Generation(String text, int promptTokens, int completionTokens, String model) {
    }

    /** 大模型节点的调用参数。stream 非空时边生成边推送 */
    public record LlmCall(String prompt, boolean inheritAgentPrompt, String evidence, boolean useHistory,
                          String message, Consumer<String> stream, String providerId, String model) {
        public LlmCall(String prompt, boolean inheritAgentPrompt, String evidence, boolean useHistory,
                       String message, Consumer<String> stream) {
            this(prompt, inheritAgentPrompt, evidence, useHistory, message, stream, null, null);
        }
    }

    /** data 是工具返回的结构化结果，下游用 {{节点.data.字段}} 引用 */
    public record ToolResult(String text, boolean failed, Map<?, ?> data) {
        public ToolResult(String text, boolean failed) {
            this(text, failed, null);
        }
    }

    /** outcome 是问路节点的出口：route、candidates、notfound、error，选候选时还有 none */
    public record NavResult(String outcome, String text, String detail) {
    }

    /** 节点要用到的平台能力；抛异常表示节点失败，走错误出口 */
    public interface Services {
        FaqResult faq(String query);

        Retrieved retrieve(String query);

        /** 节点可以自己选知识库；默认按整个流程的设置查 */
        default FaqResult faq(Node node, String query) {
            return faq(query);
        }

        default Retrieved retrieve(Node node, String query) {
            return retrieve(query);
        }

        Generation generate(LlmCall call);

        default ToolResult tool(String function, Map<String, Object> arguments) {
            throw new IllegalStateException("这里不能调用工具");
        }

        default NavResult navigate(String function, boolean select, String message) {
            throw new IllegalStateException("这里不能问路");
        }
    }

    public record Result(String reply, List<Step> path, List<String> images, List<String> videos,
                         int promptTokens, int completionTokens, String model, String faqId) {
    }

    private final WorkflowValidator validator;

    public WorkflowExecutor(WorkflowValidator validator) {
        this.validator = validator;
    }

    /** 不需要平台能力的图（开始、条件、固定回复、结束、模板） */
    public Result execute(WorkflowDefinition def, String message, Map<String, Object> inputs) {
        return execute(def, message, inputs, null, null);
    }

    /**
     * @param sink 最后一段回答的推送出口；只有「大模型 → 回复它 → 结束」这一段会边生成边推
     * @throws IllegalArgumentException 图不合法或输入不符合声明
     */
    public Result execute(WorkflowDefinition def, String message, Map<String, Object> inputs,
                          Services services, Consumer<String> sink) {
        List<WorkflowValidator.Issue> issues = validator.validate(def);
        if (!issues.isEmpty()) {
            throw new IllegalArgumentException(issues.get(0).message());
        }
        return walk(def, message, inputs, services, sink, null, new HashMap<>());
    }

    /** 单节点调试的结果：step 是走过的这一步，outputs 是它产出的变量 */
    public record NodeRun(Step step, Map<String, Object> outputs, String reply, List<String> images,
                          List<String> videos, int promptTokens, int completionTokens) {
    }

    /**
     * 只跑一个节点。只检查这个节点的配置，整张图可以还没连完。
     *
     * @param preset 上游变量的手填值，键为「节点.字段」
     */
    public NodeRun runNode(WorkflowDefinition def, String nodeId, String message, Map<String, Object> inputs,
                           Map<String, Object> preset, Services services) {
        List<WorkflowValidator.Issue> issues = validator.validateNode(def, nodeId);
        if (!issues.isEmpty()) {
            throw new IllegalArgumentException(issues.get(0).message());
        }
        Map<String, Object> variables = new HashMap<>();
        Result result = walk(def, message, inputs, services, null, nodeId, preset == null ? variables : withPreset(variables, preset));
        Map<String, Object> outputs = new LinkedHashMap<>();
        variables.forEach((k, v) -> {
            if (k.startsWith(nodeId + ".")) {
                outputs.put(k.substring(nodeId.length() + 1), v);
            }
        });
        return new NodeRun(result.path().get(0), outputs, result.reply(), result.images(), result.videos(),
                result.promptTokens(), result.completionTokens());
    }

    private static Map<String, Object> withPreset(Map<String, Object> variables, Map<String, Object> preset) {
        preset.forEach((k, v) -> {
            if (v != null && !String.valueOf(v).isEmpty()) {
                variables.put(k, v);
            }
        });
        return variables;
    }

    /** @param only 非空时只跑这一个节点；variables 由调用方给出初值，跑完从里面取产出 */
    private Result walk(WorkflowDefinition def, String message, Map<String, Object> inputs, Services services,
                        Consumer<String> sink, String only, Map<String, Object> variables) {
        if (message == null || message.isBlank() || message.length() > MAX_MESSAGE) {
            throw new IllegalArgumentException("问题不能为空，最多 " + MAX_MESSAGE + " 字");
        }
        Map<String, Node> nodes = new LinkedHashMap<>();
        def.nodes().forEach(n -> nodes.put(n.id(), n));
        Map<String, Map<String, String>> out = new HashMap<>();
        for (Edge e : def.edges()) {
            out.computeIfAbsent(e.from(), k -> new HashMap<>()).put(e.port(), e.to());
        }
        if (services == null && nodes.values().stream()
                .anyMatch(n -> (only == null || only.equals(n.id())) && needsServices(n.type()))) {
            throw new IllegalArgumentException("这个流程要查 FAQ、知识库或调用模型，请先选一个测试智能体");
        }
        Node current = nodes.values().stream().filter(n -> WorkflowDefinition.START.equals(n.type()))
                .findFirst().orElseThrow();
        // 单节点调试时手填值优先于开始节点给的值
        startVariables(current, message, inputs).forEach(variables::putIfAbsent);
        if (only != null) {
            current = nodes.get(only);
        }
        Map<String, FaqAnswer> faqs = new HashMap<>();

        List<Step> path = new ArrayList<>();
        String reply = null;
        List<String> images = new ArrayList<>();
        List<String> videos = new ArrayList<>();
        String faqId = null;
        String model = null;
        int promptTokens = 0;
        int completionTokens = 0;
        int llmCalls = 0;
        long deadline = System.currentTimeMillis() + DEADLINE_MS;
        // 校验保证无环，节点数就是步数上限
        for (int i = 0; i < nodes.size(); i++) {
            if (System.currentTimeMillis() > deadline) {
                throw new IllegalStateException("流程运行超时");
            }
            long began = System.currentTimeMillis();
            String port = "next";
            String detail = null;
            switch (current.type()) {
                case WorkflowDefinition.BRANCH -> {
                    port = "default";
                    detail = "走默认出口";
                    for (Map<?, ?> c : WorkflowValidator.cases(current)) {
                        Map<?, ?> ref = (Map<?, ?>) c.get("left");
                        Object left = variables.get(ref.get("from") + "." + ref.get("field"));
                        if (matches(String.valueOf(c.get("op")), left, c.get("right"))) {
                            port = String.valueOf(c.get("port"));
                            detail = "条件成立：" + ref.get("field") + " " + c.get("op")
                                    + (c.get("right") == null ? "" : " " + c.get("right"));
                            break;
                        }
                    }
                }
                case WorkflowDefinition.FAQ -> {
                    try {
                        FaqResult r = services.faq(current, message);
                        if (r.answer() == null) {
                            port = "miss";
                            detail = "没命中" + (r.missReason() == null ? "" : "：" + r.missReason());
                        } else {
                            port = "hit";
                            detail = r.answer().detail();
                            faqs.put(current.id(), r.answer());
                            variables.put(current.id() + ".answer", r.answer().answer());
                        }
                    } catch (RuntimeException e) {
                        port = "error";
                        detail = "FAQ 匹配失败：" + e.getMessage();
                    }
                }
                case WorkflowDefinition.RETRIEVE -> {
                    try {
                        Retrieved r = services.retrieve(current, message);
                        if (r.text() == null || r.text().isBlank()) {
                            port = "empty";
                            detail = "没有可用资料";
                        } else {
                            port = "found";
                            detail = "资料 " + r.text().length() + " 字";
                            variables.put(current.id() + ".text", r.text());
                            images.addAll(r.images());
                            videos.addAll(r.videos());
                        }
                    } catch (RuntimeException e) {
                        port = "error";
                        detail = "检索失败：" + e.getMessage();
                    }
                }
                case WorkflowDefinition.LLM -> {
                    if (++llmCalls > MAX_LLM_CALLS) {
                        throw new IllegalStateException("一轮最多调用 " + MAX_LLM_CALLS + " 次模型");
                    }
                    boolean[] emitted = {false};
                    Consumer<String> stream = sink != null && streamsToReply(current.id(), nodes, out)
                            ? text -> {
                        emitted[0] = true;
                        sink.accept(text);
                    } : null;
                    Object evidence = current.config().get("evidence");
                    try {
                        Generation g = services.generate(new LlmCall(
                                render(current.config().get("prompt"), variables),
                                !Boolean.FALSE.equals(current.config().get("inheritAgentPrompt")),
                                evidence == null ? null : (String) variables.get(evidence + ".text"),
                                !Boolean.FALSE.equals(current.config().get("useHistory")),
                                message, stream, setting(current, "providerId"), setting(current, "model")));
                        if (g.text() == null || g.text().isBlank()) {
                            throw new IllegalStateException("模型没有返回内容");
                        }
                        variables.put(current.id() + ".text", g.text());
                        promptTokens += g.promptTokens();
                        completionTokens += g.completionTokens();
                        model = g.model();
                        detail = g.model() + " · " + g.promptTokens() + " + " + g.completionTokens() + " token";
                    } catch (RuntimeException e) {
                        // 已经推给用户半段回答时不能换分支另拼一段
                        if (emitted[0]) {
                            throw e;
                        }
                        port = "error";
                        detail = "生成失败：" + e.getMessage();
                    }
                }
                case WorkflowDefinition.CLASSIFY -> {
                    if (++llmCalls > MAX_LLM_CALLS) {
                        throw new IllegalStateException("一轮最多调用 " + MAX_LLM_CALLS + " 次模型");
                    }
                    try {
                        Generation g = services.generate(new LlmCall(classifierPrompt(current), false, null, false, message, null,
                                setting(current, "providerId"), setting(current, "model")));
                        promptTokens += g.promptTokens();
                        completionTokens += g.completionTokens();
                        model = g.model();
                        port = intentOf(current, g.text());
                        detail = "unknown".equals(port) ? "分不清意图" : "意图：" + port;
                    } catch (RuntimeException e) {
                        port = "error";
                        detail = "分类失败：" + e.getMessage();
                    }
                }
                case WorkflowDefinition.TOOL -> {
                    Map<String, Object> arguments = new LinkedHashMap<>();
                    if (current.config().get("args") instanceof Map<?, ?> args) {
                        for (Map.Entry<?, ?> e : args.entrySet()) {
                            String value = render(e.getValue(), variables);
                            // 没填的参数不传，让工具用自己的默认值
                            if (!value.isBlank()) {
                                arguments.put(String.valueOf(e.getKey()), value);
                            }
                        }
                    }
                    String function = String.valueOf(current.config().get("tool"));
                    try {
                        ToolResult r = services.tool(function, arguments);
                        port = r.failed() ? "error" : "ok";
                        detail = function + (r.failed() ? " 失败：" + brief(r.text()) : " 返回 " + brief(r.text()));
                        if (!r.failed()) {
                            variables.put(current.id() + ".text", r.text());
                            flatten(current.id() + ".data", r.data(), variables, 0);
                        }
                    } catch (RuntimeException e) {
                        port = "error";
                        detail = function + " 失败：" + e.getMessage();
                    }
                }
                case WorkflowDefinition.NAVIGATE -> {
                    boolean select = WorkflowDefinition.NAV_SELECT.equals(current.config().get("mode"));
                    try {
                        NavResult r = services.navigate(String.valueOf(current.config().get("tool")), select, message);
                        port = r.outcome();
                        detail = r.detail();
                        if (!"none".equals(port)) {
                            reply = r.text();
                        }
                    } catch (RuntimeException e) {
                        port = "error";
                        detail = "问路失败：" + e.getMessage();
                        reply = "问路服务暂时不可用，请稍后再试。";
                    }
                }
                case WorkflowDefinition.TEMPLATE ->
                        variables.put(current.id() + ".text", render(current.config().get("text"), variables));
                case WorkflowDefinition.REPLY -> {
                    String from = WorkflowValidator.from(current);
                    if (from == null) {
                        reply = render(current.config().get("text"), variables);
                    } else if (faqs.containsKey(from)) {
                        FaqAnswer f = faqs.get(from);
                        reply = f.answer();
                        images.addAll(f.images());
                        videos.addAll(f.videos());
                        faqId = f.faqId();
                    } else {
                        // 单节点调试时上游是手填的，FAQ 节点填的是 answer
                        reply = String.valueOf(variables.getOrDefault(from + ".text",
                                variables.getOrDefault(from + ".answer", "")));
                    }
                }
                case WorkflowDefinition.END -> {
                    // 单节点调试结束节点时同样从这里返回
                    path.add(new Step(current.id(), current.type(), null, null, 0));
                    return new Result(reply, path, images, videos, promptTokens, completionTokens, model, faqId);
                }
                default -> {
                }
            }
            path.add(new Step(current.id(), current.type(), port, detail, System.currentTimeMillis() - began));
            if (only != null) {
                return new Result(reply, path, images, videos, promptTokens, completionTokens, model, faqId);
            }
            current = nodes.get(out.get(current.id()).get(port));
        }
        throw new IllegalStateException("流程没有走到结束节点");
    }

    private static String setting(Node node, String key) {
        return node.config().get(key) instanceof String s && !s.isBlank() ? s : null;
    }

    /** 把结构化结果摊平成变量：data.state、data.options.size、data.options.0.name */
    private static void flatten(String prefix, Object value, Map<String, Object> variables, int depth) {
        if (depth > 4 || variables.size() > 500) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            map.forEach((k, v) -> flatten(prefix + "." + k, v, variables, depth + 1));
        } else if (value instanceof List<?> list) {
            variables.put(prefix + ".size", list.size());
            for (int i = 0; i < Math.min(list.size(), 20); i++) {
                flatten(prefix + "." + i, list.get(i), variables, depth + 1);
            }
        } else if (value != null) {
            variables.put(prefix, value);
        }
    }

    static boolean needsServices(String type) {
        return WorkflowDefinition.FAQ.equals(type) || WorkflowDefinition.RETRIEVE.equals(type)
                || WorkflowDefinition.LLM.equals(type) || WorkflowDefinition.CLASSIFY.equals(type)
                || WorkflowDefinition.TOOL.equals(type) || WorkflowDefinition.NAVIGATE.equals(type);
    }

    private static String brief(String text) {
        String s = text == null ? "" : text.replace('\n', ' ').strip();
        return s.length() > 60 ? s.substring(0, 60) + "…" : s;
    }

    static String classifierPrompt(Node n) {
        StringBuilder sb = new StringBuilder("你是意图分类器，只判断用户这句话属于下面哪一类，不要回答问题。\n只输出类别代号本身，拿不准或都不像时输出 unknown。\n类别：");
        for (Map<?, ?> c : WorkflowValidator.items(n, "intents")) {
            sb.append("\n").append(c.get("port")).append("：").append(c.get("description"));
        }
        return sb.toString();
    }

    /** 模型必须原样给出配置过的代号，多说一个字都按分不清处理 */
    static String intentOf(Node n, String output) {
        String s = output == null ? "" : output.strip().replaceAll("^[\"'`「『*]+|[\"'`」』*。.]+$", "").strip();
        for (Map<?, ?> c : WorkflowValidator.items(n, "intents")) {
            if (String.valueOf(c.get("port")).equalsIgnoreCase(s)) {
                return String.valueOf(c.get("port"));
            }
        }
        return "unknown";
    }

    /** 大模型后面紧接「回复它」再结束，才能边生成边推 */
    private static boolean streamsToReply(String llmId, Map<String, Node> nodes, Map<String, Map<String, String>> out) {
        Node reply = nodes.get(out.get(llmId).get("next"));
        return WorkflowDefinition.REPLY.equals(reply.type()) && llmId.equals(WorkflowValidator.from(reply))
                && WorkflowDefinition.END.equals(nodes.get(out.get(reply.id()).get("next")).type());
    }

    private static String render(Object template, Map<String, Object> variables) {
        if (!(template instanceof String s)) {
            return "";
        }
        Matcher m = WorkflowDefinition.REFERENCE.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Object value = variables.get(m.group(1) + "." + m.group(2));
            m.appendReplacement(sb, Matcher.quoteReplacement(value == null ? "" : String.valueOf(value)));
        }
        return m.appendTail(sb).toString();
    }

    private Map<String, Object> startVariables(Node start, String message, Map<String, Object> inputs) {
        Map<String, Object> variables = new HashMap<>();
        String prefix = start.id() + ".";
        variables.put(prefix + "message", message);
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
            variables.put(prefix + "inputs." + name, value);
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
