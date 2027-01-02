package com.shimeta.workflow;

import com.shimeta.trace.ChatTraceContext;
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
    static final int MAX_LLM_CALLS = 4;
    static final long DEADLINE_MS = 60_000;
    /** 流程里有深度检索节点时放宽 */
    static final long DEEP_DEADLINE_MS = 90_000;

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

    /** figures 是图文知识库里和资料相关的文档原图 */
    public record Retrieved(String text, List<String> images, List<String> videos,
                            List<com.shimeta.model.ChatAttachment> figures) {
        public Retrieved(String text, List<String> images, List<String> videos) {
            this(text, images, videos, List.of());
        }
    }

    /**
     * 深度检索节点的结果。port 为 complete / partial / empty / error；detail 写进运行记录
     */
    public record DeepResult(String port, String detail, String text, List<Map<String, Object>> facts,
                             List<Map<String, Object>> missing, String coverage, String stopReason, Boolean listComplete,
                             Retrieved media, int promptTokens, int completionTokens) {
        public static DeepResult error(String reason) {
            return new DeepResult("error", reason, null, List.of(), List.of(), "ERROR", null, null, null, 0, 0);
        }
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

    /** 调用子流程或智能体的结果 */
    public record Called(String text, boolean failed, List<String> images, List<String> videos,
                         int promptTokens, int completionTokens) {
        public static Called failure(String reason) {
            return new Called(reason, true, List.of(), List.of(), 0, 0);
        }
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

        /** @param remainingMs 这一轮流程还剩的时间，节点不能超过它 */
        default DeepResult deepRetrieve(Node node, String query, long remainingMs) {
            return DeepResult.error("这里不能用深度检索");
        }

        /** 发 HTTP 请求。variables 是当前可引用的值，密钥由实现方自己取 */
        default ToolResult http(Node node, Map<String, Object> variables) {
            throw new IllegalStateException("这里不能发请求");
        }

        /** 不含密钥的环境变量 */
        default Map<String, String> env() {
            return Map.of();
        }

        /** 结构化名单查询，返回值的 answer 为空表示没查到 */
        default FaqResult entity(Node node, String query) {
            throw new IllegalStateException("这里不能查实体");
        }

        default boolean hasHistory() {
            return false;
        }

        /** 转人工时通知值班群 */
        default void handoff(Node node, String question) {
        }

        default Called subflow(Node node, String message, Map<String, Object> inputs) {
            throw new IllegalStateException("这里不能调用子流程");
        }

        default Called agent(Node node, String message) {
            throw new IllegalStateException("这里不能调用智能体");
        }

        default ToolResult tool(String function, Map<String, Object> arguments) {
            throw new IllegalStateException("这里不能调用工具");
        }

        /** 本会话记下的变量 */
        default Map<String, Object> session() {
            return Map.of();
        }

        /** value 为 null 表示清掉 */
        default void remember(String name, Object value, int minutes) {
        }
    }

    public record Result(String reply, List<Step> path, List<String> images, List<String> videos,
                         int promptTokens, int completionTokens, String model, String faqId,
                         List<String> options, Pause pause, List<com.shimeta.model.ChatAttachment> figures,
                         List<Map<String, Object>> fields) {
        public Result(String reply, List<Step> path, List<String> images, List<String> videos,
                      int promptTokens, int completionTokens, String model, String faqId,
                      List<String> options, Pause pause, List<com.shimeta.model.ChatAttachment> figures) {
            this(reply, path, images, videos, promptTokens, completionTokens, model, faqId, options, pause, figures,
                    List.of());
        }

        public Result(String reply, List<Step> path, List<String> images, List<String> videos,
                      int promptTokens, int completionTokens, String model, String faqId,
                      List<String> options, Pause pause) {
            this(reply, path, images, videos, promptTokens, completionTokens, model, faqId, options, pause, List.of());
        }

        public Result(String reply, List<Step> path, List<String> images, List<String> videos,
                      int promptTokens, int completionTokens, String model, String faqId) {
            this(reply, path, images, videos, promptTokens, completionTokens, model, faqId, List.of(), null, List.of());
        }
    }

    /** 停在「选项」节点时要记下的东西 */
    public record Pause(String nodeId, String message, Map<String, Object> variables) {
    }

    /** 用户选了某一项后从哪里接着走 */
    public record Resume(String nodeId, String port, Map<String, Object> variables) {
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
        return walk(def, message, inputs, services, sink, null, new HashMap<>(), null);
    }

    /** 用户在「选项」节点选了一项，从那个出口接着走 */
    public Result resume(WorkflowDefinition def, String message, Map<String, Object> inputs, Services services,
                         Consumer<String> sink, Resume resume) {
        List<WorkflowValidator.Issue> issues = validator.validate(def);
        if (!issues.isEmpty()) {
            throw new IllegalArgumentException(issues.get(0).message());
        }
        return walk(def, message, inputs, services, sink, null, new HashMap<>(), resume);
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
        Result result = walk(def, message, inputs, services, null, nodeId,
                preset == null ? variables : withPreset(variables, preset), null);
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
                        Consumer<String> sink, String only, Map<String, Object> variables, Resume resume) {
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
        // 结构化的值（工具结果、提取结果、会话变量）另存一份原样的，列表要整个写进会话时用
        Map<String, Object> objects = new HashMap<>();
        if (services != null) {
            services.env().forEach((name, value) -> variables.put(WorkflowDefinition.ENV + "." + name, value));
            services.session().forEach((name, value) -> {
                objects.put(WorkflowDefinition.SESSION + "." + name, value);
                flatten(WorkflowDefinition.SESSION + "." + name, value, variables, 0);
            });
        }

        List<Step> path = new ArrayList<>();
        // 改写节点之后，下游查知识和问模型都用改写后的问题
        String query = message;
        if (resume != null) {
            variables.putAll(resume.variables());
            Node paused = nodes.get(resume.nodeId());
            if (WorkflowDefinition.FORM.equals(paused.type())) {
                Map<String, Object> data = formData(paused, variables);
                objects.put(paused.id() + ".data", data);
                path.add(new Step(paused.id(), paused.type(), resume.port(),
                        "done".equals(resume.port()) ? "填好了 " + data.size() + " 项" : "取消了", 0));
            } else {
                variables.put(resume.nodeId() + ".choice", portLabel(paused, resume.port()));
                path.add(new Step(resume.nodeId(), WorkflowDefinition.OPTIONS, resume.port(),
                        "选了「" + variables.get(resume.nodeId() + ".choice") + "」", 0));
            }
            current = nodes.get(out.get(resume.nodeId()).get(resume.port()));
        }
        String reply = null;
        List<String> images = new ArrayList<>();
        List<String> videos = new ArrayList<>();
        Map<String, com.shimeta.model.ChatAttachment> figures = new LinkedHashMap<>();
        String faqId = null;
        String model = null;
        int promptTokens = 0;
        int completionTokens = 0;
        int llmCalls = 0;
        long deadline = System.currentTimeMillis() + (def.nodes().stream()
                .anyMatch(n -> WorkflowDefinition.DEEP_RETRIEVE.equals(n.type())) ? DEEP_DEADLINE_MS : DEADLINE_MS);
        // 试运行打开了调用链分析时才不为空
        ChatTraceContext context = ChatTraceContext.current();
        ChatTraceContext trace = context != null && context.tracesWorkflowNodes() ? context : null;
        // 校验保证无环，节点数就是步数上限
        for (int i = 0; i < nodes.size(); i++) {
            if (System.currentTimeMillis() > deadline) {
                throw new IllegalStateException("流程运行超时");
            }
            long began = System.currentTimeMillis();
            String port = "next";
            String detail = null;
            String traced = trace == null ? null : traceStart(trace, current, query, variables);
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
                        FaqResult r = services.faq(current, query);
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
                case WorkflowDefinition.DEEP_RETRIEVE -> {
                    try {
                        String ask = current.config().get("query") instanceof String t && !t.isBlank()
                                ? render(t, variables) : query;
                        DeepResult r = services.deepRetrieve(current, ask == null || ask.isBlank() ? query : ask,
                                deadline - System.currentTimeMillis());
                        port = r.port();
                        detail = r.detail();
                        promptTokens += r.promptTokens();
                        completionTokens += r.completionTokens();
                        if (!"error".equals(port)) {
                            String prefix = current.id() + ".";
                            variables.put(prefix + "text", r.text());
                            variables.put(prefix + "coverage", r.coverage());
                            variables.put(prefix + "stopReason", r.stopReason());
                            if (r.listComplete() != null) {
                                variables.put(prefix + "listComplete", r.listComplete());
                            }
                            objects.put(prefix + "facts", r.facts());
                            objects.put(prefix + "missing", r.missing());
                            flatten(prefix + "facts", r.facts(), variables, 0);
                            flatten(prefix + "missing", r.missing(), variables, 0);
                            if (r.media() != null) {
                                images.addAll(r.media().images());
                                videos.addAll(r.media().videos());
                                r.media().figures().forEach(f -> {
                                    if (figures.size() < MAX_FIGURES) {
                                        figures.putIfAbsent(f.figureId(), f);
                                    }
                                });
                            }
                        }
                    } catch (RuntimeException e) {
                        port = "error";
                        detail = "深度检索失败：" + e.getMessage();
                    }
                }
                case WorkflowDefinition.RETRIEVE -> {
                    try {
                        Retrieved r = services.retrieve(current, query);
                        if (r.text() == null || r.text().isBlank()) {
                            port = "empty";
                            detail = "没有可用资料";
                        } else {
                            port = "found";
                            detail = "资料 " + r.text().length() + " 字";
                            variables.put(current.id() + ".text", r.text());
                            images.addAll(r.images());
                            videos.addAll(r.videos());
                            r.figures().forEach(f -> {
                                if (figures.size() < MAX_FIGURES) {
                                    figures.putIfAbsent(f.figureId(), f);
                                }
                            });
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
                        LlmCall call = new LlmCall(
                                render(current.config().get("prompt"), variables),
                                !Boolean.FALSE.equals(current.config().get("inheritAgentPrompt")),
                                evidence == null ? null : (String) variables.get(evidence + ".text"),
                                !Boolean.FALSE.equals(current.config().get("useHistory")),
                                query, stream, setting(current, "providerId"), setting(current, "model"));
                        Generation g = null;
                        for (int attempt = 0; g == null; attempt++) {
                            try {
                                g = services.generate(call);
                                if (g.text() == null || g.text().isBlank()) {
                                    g = null;
                                    throw new IllegalStateException("模型没有返回内容");
                                }
                            } catch (RuntimeException e) {
                                // 已经推给用户半段回答时不能重试
                                if (emitted[0] || attempt >= retries(current)) {
                                    throw e;
                                }
                            }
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
                        String fallback = render(current.config().get("fallback"), variables);
                        if (!fallback.isBlank()) {
                            variables.put(current.id() + ".text", fallback);
                            detail = "生成失败，用默认值：" + e.getMessage();
                        } else {
                            port = "error";
                            detail = "生成失败：" + e.getMessage();
                        }
                    }
                }
                case WorkflowDefinition.CLASSIFY -> {
                    if (++llmCalls > MAX_LLM_CALLS) {
                        throw new IllegalStateException("一轮最多调用 " + MAX_LLM_CALLS + " 次模型");
                    }
                    try {
                        Generation g = services.generate(new LlmCall(classifierPrompt(current), false, null, false, query, null,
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
                        ToolResult r = attempt(current, () -> services.tool(function, arguments));
                        String fallback = r.failed() ? render(current.config().get("fallback"), variables) : "";
                        port = r.failed() && fallback.isBlank() ? "error" : "ok";
                        detail = function + (r.failed() ? " 失败：" + brief(r.text()) : " 返回 " + brief(r.text()));
                        if (!fallback.isBlank()) {
                            variables.put(current.id() + ".text", fallback);
                            detail += "，用默认值";
                        } else if (!r.failed()) {
                            variables.put(current.id() + ".text", r.text());
                            flatten(current.id() + ".data", r.data(), variables, 0);
                            objects.put(current.id() + ".data", r.data());
                        }
                    } catch (RuntimeException e) {
                        port = "error";
                        detail = function + " 失败：" + e.getMessage();
                    }
                }
                case WorkflowDefinition.SUBFLOW, WorkflowDefinition.AGENT -> {
                    boolean sub = WorkflowDefinition.SUBFLOW.equals(current.type());
                    String text = render(current.config().get("message"), variables);
                    String ask = text.isBlank() ? query : text;
                    Map<String, Object> arguments = new LinkedHashMap<>();
                    if (current.config().get("args") instanceof Map<?, ?> args) {
                        for (Map.Entry<?, ?> arg : args.entrySet()) {
                            String value = render(arg.getValue(), variables);
                            if (!value.isBlank()) {
                                arguments.put(String.valueOf(arg.getKey()), value);
                            }
                        }
                    }
                    Called r;
                    try {
                        r = sub ? services.subflow(current, ask, arguments) : services.agent(current, ask);
                    } catch (RuntimeException ex) {
                        r = Called.failure(ex.getMessage() == null ? "调用失败" : ex.getMessage());
                    }
                    promptTokens += r.promptTokens();
                    completionTokens += r.completionTokens();
                    String fallback = r.failed() ? render(current.config().get("fallback"), variables) : "";
                    port = r.failed() && fallback.isBlank() ? "error" : "ok";
                    detail = r.failed() ? "失败：" + brief(r.text()) : "返回 " + brief(r.text());
                    if (!fallback.isBlank()) {
                        variables.put(current.id() + ".text", fallback);
                        detail += "，用默认值";
                    } else if (!r.failed()) {
                        variables.put(current.id() + ".text", r.text());
                        // 回复节点引用它时，图片和视频跟着回答走
                        faqs.put(current.id(), new FaqAnswer(r.text(), r.images(), r.videos(), null, null));
                    }
                }
                case WorkflowDefinition.EXTRACT -> {
                    Map<String, Object> found = new LinkedHashMap<>();
                    List<String> missing = new ArrayList<>();
                    try {
                        for (Map<?, ?> f : WorkflowValidator.items(current, "fields")) {
                            String name = String.valueOf(f.get("name"));
                            String kind = String.valueOf(f.get("kind"));
                            Object value;
                            if ("custom".equals(kind)) {
                                if (++llmCalls > MAX_LLM_CALLS) {
                                    throw new IllegalStateException("一轮最多调用 " + MAX_LLM_CALLS + " 次模型");
                                }
                                Generation g = services.generate(new LlmCall(extractPrompt(f), false, null, false, query,
                                        null, setting(current, "providerId"), setting(current, "model")));
                                promptTokens += g.promptTokens();
                                completionTokens += g.completionTokens();
                                model = g.model();
                                value = extracted(g.text());
                            } else {
                                value = Extractors.extract(kind, query);
                            }
                            if (value == null) {
                                missing.add(name);
                                continue;
                            }
                            found.put(name, value);
                            // 序号从 1 开始给人看，多给一个从 0 开始的给工具用
                            if ("choice".equals(kind)) {
                                found.put(name + "_index", (Integer) value - 1);
                            }
                        }
                        if (missing.isEmpty()) {
                            port = "found";
                            detail = brief(String.valueOf(found));
                            objects.put(current.id() + ".data", found);
                            flatten(current.id() + ".data", found, variables, 0);
                        } else {
                            port = "missing";
                            detail = "没取到：" + String.join("、", missing);
                        }
                    } catch (RuntimeException e) {
                        port = "error";
                        detail = "提取失败：" + e.getMessage();
                    }
                }
                case WorkflowDefinition.SET -> {
                    String name = String.valueOf(current.config().get("name"));
                    String prefix = WorkflowDefinition.SESSION + "." + name;
                    boolean clear = "clear".equals(current.config().get("action"));
                    Object value = null;
                    if (!clear) {
                        String template = String.valueOf(current.config().get("value"));
                        Matcher single = WorkflowDefinition.REFERENCE.matcher(template.strip());
                        // 整个值就是一个引用时原样记下，列表和对象不会变成文字
                        value = single.matches() ? lookup(single.group(1) + "." + single.group(2), objects, variables)
                                : render(template, variables);
                        if (value instanceof String t && t.isBlank()) {
                            value = null;
                        }
                    }
                    int minutes = current.config().get("minutes") instanceof Number n ? n.intValue()
                            : WorkflowSessions.DEFAULT_MINUTES;
                    if (services != null) {
                        services.remember(name, value, minutes);
                    }
                    variables.keySet().removeIf(k -> k.equals(prefix) || k.startsWith(prefix + "."));
                    objects.remove(prefix);
                    if (value != null) {
                        objects.put(prefix, value);
                        flatten(prefix, value, variables, 0);
                    }
                    detail = (value == null ? "清掉 " : "记下 ") + name;
                }
                case WorkflowDefinition.HTTP -> {
                    Map<String, Object> snapshot = new HashMap<>(variables);
                    Node node = current;
                    try {
                        ToolResult r = attempt(current, () -> services.http(node, snapshot));
                        String fallback = r.failed() ? render(current.config().get("fallback"), variables) : "";
                        port = r.failed() && fallback.isBlank() ? "error" : "ok";
                        detail = current.config().getOrDefault("method", "GET") + " " + (r.failed() ? "失败：" + brief(r.text()) : "返回 " + brief(r.text()));
                        if (!fallback.isBlank()) {
                            variables.put(current.id() + ".text", fallback);
                            detail += "，用默认值";
                        } else if (!r.failed()) {
                            variables.put(current.id() + ".text", r.text());
                            flatten(current.id() + ".data", r.data(), variables, 0);
                            objects.put(current.id() + ".data", r.data());
                        }
                    } catch (RuntimeException e) {
                        port = "error";
                        detail = "请求失败：" + e.getMessage();
                    }
                }
                case WorkflowDefinition.LOOP -> {
                    Loop loop = loop(current, variables, objects, services, deadline);
                    port = loop.failed() == 0 ? "ok" : "error";
                    detail = "处理 " + loop.results().size() + " 项" + (loop.failed() == 0 ? "" : "，失败 " + loop.failed() + " 项：" + brief(loop.error()));
                    Map<String, Object> data = new LinkedHashMap<>();
                    data.put("results", loop.results());
                    data.put("size", loop.results().size());
                    variables.put(current.id() + ".text", String.join("\n", loop.texts()));
                    flatten(current.id() + ".data", data, variables, 0);
                    objects.put(current.id() + ".data", data);
                }
                case WorkflowDefinition.TRANSFORM -> {
                    Map<String, Object> data = new LinkedHashMap<>();
                    try {
                        for (Map<?, ?> o : WorkflowValidator.items(current, "outputs")) {
                            data.put(String.valueOf(o.get("name")), SafeExpressions.evaluate(
                                    String.valueOf(o.get("expression")), path2 -> lookup(path2, objects, variables)));
                        }
                        flatten(current.id() + ".data", data, variables, 0);
                        objects.put(current.id() + ".data", data);
                        detail = brief(String.valueOf(data));
                    } catch (RuntimeException e) {
                        port = "error";
                        detail = "处理失败：" + e.getMessage();
                    }
                }
                case WorkflowDefinition.ENTITY -> {
                    try {
                        FaqResult r = services.entity(current, query);
                        if (r.answer() == null) {
                            port = "miss";
                            detail = "名单里没查到";
                        } else {
                            port = "hit";
                            detail = r.answer().detail();
                            variables.put(current.id() + ".answer", r.answer().answer());
                        }
                    } catch (RuntimeException e) {
                        port = "error";
                        detail = "查询失败：" + e.getMessage();
                    }
                }
                case WorkflowDefinition.REWRITE -> {
                    detail = "没有历史，原样使用";
                    if (services != null && services.hasHistory()) {
                        if (++llmCalls > MAX_LLM_CALLS) {
                            throw new IllegalStateException("一轮最多调用 " + MAX_LLM_CALLS + " 次模型");
                        }
                        try {
                            Generation g = services.generate(new LlmCall(REWRITE_PROMPT, false, null, true, query, null,
                                    setting(current, "providerId"), setting(current, "model")));
                            promptTokens += g.promptTokens();
                            completionTokens += g.completionTokens();
                            model = g.model();
                            String rewritten = extracted(g.text());
                            if (rewritten != null) {
                                query = rewritten;
                            }
                            detail = brief(query);
                        } catch (RuntimeException e) {
                            detail = "改写失败，原样使用：" + e.getMessage();
                        }
                    }
                    variables.put(current.id() + ".text", query);
                }
                case WorkflowDefinition.OPTIONS -> {
                    List<String> labels = WorkflowValidator.items(current, "options").stream()
                            .map(o -> String.valueOf(o.get("label"))).toList();
                    StringBuilder text = new StringBuilder(render(current.config().get("text"), variables));
                    for (int n = 0; n < labels.size(); n++) {
                        text.append(n == 0 ? "\n\n" : "\n").append(n + 1).append(". ").append(labels.get(n));
                    }
                    path.add(new Step(current.id(), current.type(), null, "等用户选择", 0));
                    traceEnd(trace, traced, current, null, "等用户选择", variables);
                    return new Result(text.toString(), path, images, videos, promptTokens, completionTokens, model,
                            faqId, labels, only != null ? null : new Pause(current.id(), query, variables));
                }
                case WorkflowDefinition.FORM -> {
                    List<Map<?, ?>> fields = WorkflowValidator.items(current, "fields");
                    String intro = render(current.config().get("text"), variables);
                    path.add(new Step(current.id(), current.type(), null, "等用户填写", 0));
                    traceEnd(trace, traced, current, null, "等用户填写", variables);
                    Result asked = result(formPrompt(intro, fields), path, images, videos, promptTokens,
                            completionTokens, model, faqId, figures);
                    return new Result(asked.reply(), path, images, videos, promptTokens, completionTokens, model,
                            faqId, List.of(), only != null ? null : new Pause(current.id(), query, variables),
                            asked.figures(), formFields(fields));
                }
                case WorkflowDefinition.HANDOFF -> {
                    reply = render(current.config().get("text"), variables);
                    if (services != null) {
                        services.handoff(current, query);
                    }
                    detail = "已转人工";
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
                    // 额外附带的图片地址，一行一个
                    for (String url : render(current.config().get("images"), variables).split("\\R")) {
                        if (url.strip().startsWith("http://") || url.strip().startsWith("https://") || url.strip().startsWith("/")) {
                            images.add(url.strip());
                        }
                    }
                }
                case WorkflowDefinition.END -> {
                    // 单节点调试结束节点时同样从这里返回
                    path.add(new Step(current.id(), current.type(), null, null, 0));
                    traceEnd(trace, traced, current, null, null, variables);
                    return result(reply, path, images, videos, promptTokens, completionTokens, model, faqId, figures);
                }
                default -> {
                }
            }
            path.add(new Step(current.id(), current.type(), port, detail, System.currentTimeMillis() - began));
            traceEnd(trace, traced, current, port, detail, variables);
            if (only != null) {
                return result(reply, path, images, videos, promptTokens, completionTokens, model, faqId, figures);
            }
            current = nodes.get(out.get(current.id()).get(port));
        }
        throw new IllegalStateException("流程没有走到结束节点");
    }

    private static final int TRACE_VALUE_CHARS = 2000;

    /** 记一个节点开始：带上它配置里引用到的上游值，并让后面的检索、模型、工具步骤挂在它下面 */
    private static String traceStart(ChatTraceContext trace, Node node, String query, Map<String, Object> variables) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("query", brief(query, TRACE_VALUE_CHARS));
        references(node.config(), variables, inputs);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("nodeId", node.id());
        detail.put("nodeType", node.type());
        detail.put("inputs", inputs);
        String id = trace.startStep("NODE", node.id(), null, detail);
        trace.pushParent(id);
        return id;
    }

    private static void traceEnd(ChatTraceContext trace, String id, Node node, String port, String note,
                                 Map<String, Object> variables) {
        if (trace == null || id == null) {
            return;
        }
        Map<String, Object> outputs = new LinkedHashMap<>();
        String prefix = node.id() + ".";
        variables.forEach((key, value) -> {
            if (key.startsWith(prefix) && outputs.size() < 20) {
                outputs.put(key.substring(prefix.length()), brief(String.valueOf(value), TRACE_VALUE_CHARS));
            }
        });
        Map<String, Object> detail = new LinkedHashMap<>();
        if (port != null) {
            detail.put("port", port);
        }
        if (!outputs.isEmpty()) {
            detail.put("outputs", outputs);
        }
        trace.popParent(id);
        if ("error".equals(port)) {
            trace.failStep(id, note == null ? "节点出错" : note, detail);
        } else {
            trace.finishStep(id, note, detail);
        }
    }

    private static String brief(String text, int max) {
        return ChatTraceContext.truncate(text, max);
    }

    /** 找出配置里 {{节点.字段}} 引用和条件左值，记下运行时实际取到的值 */
    private static void references(Object config, Map<String, Object> variables, Map<String, Object> out) {
        if (config instanceof Map<?, ?> map) {
            if (map.get("from") instanceof String from && map.get("field") instanceof String field) {
                put(from + "." + field, variables, out);
            }
            map.values().forEach(v -> references(v, variables, out));
        } else if (config instanceof List<?> list) {
            list.forEach(v -> references(v, variables, out));
        } else if (config instanceof String text) {
            Matcher m = WorkflowDefinition.REFERENCE.matcher(text);
            while (m.find()) {
                put(m.group(1) + "." + m.group(2), variables, out);
            }
        }
    }

    private static void put(String key, Map<String, Object> variables, Map<String, Object> out) {
        if (variables.containsKey(key) && out.size() < 20) {
            out.put(key, brief(String.valueOf(variables.get(key)), TRACE_VALUE_CHARS));
        }
    }

    static final int MAX_LOOP = 10;
    static final int MAX_FIGURES = 3;

    private static Result result(String reply, List<Step> path, List<String> images, List<String> videos,
                                 int promptTokens, int completionTokens, String model, String faqId,
                                 Map<String, com.shimeta.model.ChatAttachment> figures) {
        return new Result(reply, path, images, videos, promptTokens, completionTokens, model, faqId, List.of(), null,
                List.copyOf(figures.values()));
    }
    private static final java.util.concurrent.ExecutorService PARALLEL = java.util.concurrent.Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "workflow-loop");
        t.setDaemon(true);
        return t;
    });

    private record Loop(List<Object> results, List<String> texts, int failed, String error) {
    }

    private static int retries(Node n) {
        return n.config().get("retry") instanceof Number r ? Math.max(0, Math.min(3, r.intValue())) : 0;
    }

    /** 失败了按节点配置重试，最后一次的结果或异常原样给出 */
    private static ToolResult attempt(Node n, java.util.function.Supplier<ToolResult> call) {
        for (int i = 0; ; i++) {
            try {
                ToolResult r = call.get();
                if (!r.failed() || i >= retries(n)) {
                    return r;
                }
            } catch (RuntimeException e) {
                if (i >= retries(n)) {
                    throw e;
                }
            }
        }
    }

    /** 列表每一项跑一次请求或工具；只有请求可以同时发（工具调用依赖当前线程上的会话信息） */
    private Loop loop(Node node, Map<String, Object> variables, Map<String, Object> objects, Services services,
                      long deadline) {
        Object source = node.config().get("list") instanceof Map<?, ?> ref
                ? lookup(ref.get("from") + "." + ref.get("field"), objects, variables) : null;
        if (!(source instanceof List<?> list)) {
            return new Loop(List.of(), List.of(), 1, "要处理的不是列表");
        }
        int max = node.config().get("max") instanceof Number m ? Math.max(1, Math.min(MAX_LOOP, m.intValue())) : MAX_LOOP;
        boolean http = !"tool".equals(node.config().get("action"));
        List<java.util.function.Supplier<ToolResult>> jobs = new ArrayList<>();
        for (int i = 0; i < Math.min(list.size(), max); i++) {
            Map<String, Object> scope = new HashMap<>(variables);
            Object item = list.get(i);
            flatten("item", item, scope, 0);
            scope.put("item.value", item);
            scope.put("item.index", i + 1);
            if (http) {
                jobs.add(() -> attempt(node, () -> services.http(node, scope)));
            } else {
                Map<String, Object> arguments = new LinkedHashMap<>();
                if (node.config().get("args") instanceof Map<?, ?> args) {
                    args.forEach((k, v) -> {
                        String value = render(v, scope);
                        if (!value.isBlank()) {
                            arguments.put(String.valueOf(k), value);
                        }
                    });
                }
                String function = String.valueOf(node.config().get("tool"));
                jobs.add(() -> attempt(node, () -> services.tool(function, arguments)));
            }
        }
        List<java.util.concurrent.Future<ToolResult>> running = http && Boolean.TRUE.equals(node.config().get("parallel"))
                ? jobs.stream().map(job -> PARALLEL.submit(job::get)).toList() : null;
        List<Object> results = new ArrayList<>();
        List<String> texts = new ArrayList<>();
        int failed = 0;
        String error = "";
        for (int i = 0; i < jobs.size(); i++) {
            ToolResult r;
            try {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) {
                    throw new IllegalStateException("流程运行超时");
                }
                r = running == null ? jobs.get(i).get()
                        : running.get(i).get(left, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                r = new ToolResult(e.getCause() == null ? e.getMessage() : e.getCause().getMessage(), true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("流程被中断", e);
            } catch (java.util.concurrent.TimeoutException e) {
                r = new ToolResult("超时", true);
            } catch (RuntimeException e) {
                r = new ToolResult(e.getMessage(), true);
            }
            if (r.failed()) {
                failed++;
                error = r.text();
            } else {
                results.add(r.data() != null ? r.data() : r.text());
                texts.add(r.text());
            }
        }
        return new Loop(results, texts, failed, error);
    }

    static final String REWRITE_PROMPT = "结合上面的对话，把用户最后这句话改写成一个不看上文也能懂的完整问题。只输出改写后的问题，不要回答，不要解释。";

    public static String chosenLabel(Node n, String port) {
        return portLabel(n, port);
    }

    static String portLabel(Node n, String port) {
        return WorkflowValidator.items(n, "options").stream().filter(o -> port.equals(o.get("port")))
                .map(o -> String.valueOf(o.get("label"))).findFirst().orElse(port);
    }

    /** 用户回的是哪一项：序号、整句相同，或只和一项互相包含 */
    public static String chosenPort(Node n, String answer) {
        List<Map<?, ?>> options = WorkflowValidator.items(n, "options");
        String s = answer == null ? "" : answer.strip().replaceAll("[。.！!、\\s]+$", "");
        if (s.matches("\\d{1,2}")) {
            int i = Integer.parseInt(s);
            return i >= 1 && i <= options.size() ? String.valueOf(options.get(i - 1).get("port")) : null;
        }
        for (Map<?, ?> o : options) {
            if (String.valueOf(o.get("label")).strip().equalsIgnoreCase(s)) {
                return String.valueOf(o.get("port"));
            }
        }
        List<Map<?, ?>> close = options.stream().filter(o -> {
            String label = String.valueOf(o.get("label")).strip();
            return s.length() >= 2 && (label.contains(s) || s.contains(label) && s.length() <= label.length() + 4);
        }).toList();
        return close.size() == 1 ? String.valueOf(close.get(0).get("port")) : null;
    }

    /** 用户对表单的一次回复：port 为空表示还没填齐，reply 是追问 */
    public record FormTurn(String port, String reply, Map<String, Object> variables,
                           List<Map<String, Object>> fields) {
    }

    /** 返回 null 表示这句话和表单无关，按新问题处理 */
    public static FormTurn fill(Node node, Map<String, Object> saved, String message) {
        Map<String, Object> variables = new HashMap<>(saved);
        if (FormParser.cancelled(message)) {
            return new FormTurn("cancel", null, variables, List.of());
        }
        List<Map<?, ?>> fields = WorkflowValidator.items(node, "fields");
        String prefix = node.id() + ".data.";
        List<Map<?, ?>> missing = fields.stream().filter(f -> !variables.containsKey(prefix + f.get("name"))).toList();
        FormParser.Parsed parsed = FormParser.parse(fields, missing, message);
        if (parsed.values().isEmpty() && parsed.invalid().isEmpty()) {
            return null;
        }
        parsed.values().forEach((name, value) -> variables.put(prefix + name, value));
        List<Map<?, ?>> left = fields.stream().filter(f -> !variables.containsKey(prefix + f.get("name"))).toList();
        if (left.isEmpty()) {
            return new FormTurn("done", null, variables, List.of());
        }
        StringBuilder reply = new StringBuilder();
        if (!parsed.invalid().isEmpty()) {
            reply.append("「").append(String.join("」「", parsed.invalid())).append("」格式不对。\n");
        }
        reply.append("还差：").append(String.join("、", left.stream().map(WorkflowExecutor::fieldHint).toList()))
                .append("。回复「取消」退出。");
        return new FormTurn(null, reply.toString(), variables, formFields(left));
    }

    private static Map<String, Object> formData(Node node, Map<String, Object> variables) {
        Map<String, Object> data = new LinkedHashMap<>();
        for (Map<?, ?> f : WorkflowValidator.items(node, "fields")) {
            Object value = variables.get(node.id() + ".data." + f.get("name"));
            if (value != null) {
                data.put(String.valueOf(f.get("name")), value);
            }
        }
        return data;
    }

    private static String fieldHint(Map<?, ?> field) {
        List<String> choices = "choice".equals(field.get("kind")) ? FormParser.choices(field) : List.of();
        return field.get("label") + (choices.isEmpty() ? "" : "（" + String.join(" / ", choices) + "）");
    }

    private static String formPrompt(String intro, List<Map<?, ?>> fields) {
        String example = String.join("，", fields.stream().map(f -> f.get("label") + "：…").toList());
        return intro + "\n\n请告诉我：" + String.join("、", fields.stream().map(WorkflowExecutor::fieldHint).toList())
                + "。\n可以这样回：" + example + "\n回复「取消」退出。";
    }

    /** 给能画表单的页面用 */
    private static List<Map<String, Object>> formFields(List<Map<?, ?>> fields) {
        return fields.stream().map(f -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", f.get("name"));
            m.put("label", f.get("label"));
            m.put("kind", f.get("kind") == null ? "text" : f.get("kind"));
            if ("choice".equals(f.get("kind"))) {
                m.put("choices", FormParser.choices(f));
            }
            return m;
        }).toList();
    }

    static String extractPrompt(Map<?, ?> field) {
        return "你是信息提取器。从用户这句话里找出下面要的内容，只回内容本身，不要解释。找不到就只回 none。\n要找的内容："
                + field.get("description");
    }

    private static String extracted(String output) {
        String s = output == null ? "" : output.strip().replaceAll("^[\"'`「」*]+|[\"'`「」*。]+$", "").strip();
        return s.isEmpty() || "none".equalsIgnoreCase(s) || s.length() > 500 ? null : s;
    }

    private static Object lookup(String path, Map<String, Object> objects, Map<String, Object> variables) {
        for (Map.Entry<String, Object> root : objects.entrySet()) {
            if (path.equals(root.getKey())) {
                return root.getValue();
            }
            if (path.startsWith(root.getKey() + ".")) {
                Object value = root.getValue();
                for (String part : path.substring(root.getKey().length() + 1).split("\\.")) {
                    if (value instanceof Map<?, ?> m) {
                        value = m.get(part);
                    } else if (value instanceof List<?> l && part.matches("\\d{1,3}") && Integer.parseInt(part) < l.size()) {
                        value = l.get(Integer.parseInt(part));
                    } else {
                        return variables.get(path);
                    }
                }
                return value;
            }
        }
        return variables.get(path);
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
                || WorkflowDefinition.DEEP_RETRIEVE.equals(type)
                || WorkflowDefinition.LLM.equals(type) || WorkflowDefinition.CLASSIFY.equals(type)
                || WorkflowDefinition.TOOL.equals(type) || WorkflowDefinition.EXTRACT.equals(type)
                || WorkflowDefinition.ENTITY.equals(type) || WorkflowDefinition.REWRITE.equals(type)
                || WorkflowDefinition.HTTP.equals(type) || WorkflowDefinition.LOOP.equals(type)
                || WorkflowDefinition.SUBFLOW.equals(type) || WorkflowDefinition.AGENT.equals(type);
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

    static String render(Object template, Map<String, Object> variables) {
        if (!(template instanceof String s)) {
            return "";
        }
        // 先展开列表：{{#each 节点.字段}}{{index}}. {{item.name}}{{/each}}
        Matcher each = WorkflowDefinition.EACH.matcher(s);
        StringBuilder expanded = new StringBuilder();
        while (each.find()) {
            String path = each.group(1) + "." + each.group(2);
            int size = variables.get(path + ".size") instanceof Number n ? Math.min(n.intValue(), 20) : 0;
            StringBuilder items = new StringBuilder();
            for (int i = 0; i < size; i++) {
                Matcher item = WorkflowDefinition.ITEM.matcher(each.group(3));
                StringBuilder one = new StringBuilder();
                while (item.find()) {
                    Object value = "index".equals(item.group(1)) ? Integer.valueOf(i + 1)
                            : variables.get(path + "." + i + (item.group(2) == null ? "" : item.group(2)));
                    item.appendReplacement(one, Matcher.quoteReplacement(value == null ? "" : String.valueOf(value)));
                }
                items.append(item.appendTail(one));
            }
            each.appendReplacement(expanded, Matcher.quoteReplacement(items.toString()));
        }
        Matcher m = WorkflowDefinition.REFERENCE.matcher(each.appendTail(expanded).toString());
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
