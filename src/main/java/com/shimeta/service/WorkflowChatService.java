package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.FaqDirectSettings;
import com.shimeta.security.CurrentActor;
import com.shimeta.workflow.WorkflowDefinition;
import com.shimeta.workflow.WorkflowExecutor;
import com.shimeta.workflow.WorkflowException;
import com.shimeta.workflow.WorkflowVersion;
import com.shimeta.workflow.WorkflowVersionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/** 工作流和平台能力之间的适配：找线上版本，给执行器提供 FAQ、检索和模型调用。 */
@Service
public class WorkflowChatService {

    /** 调用线上版本一轮的结果 */
    public record Run(WorkflowExecutor.Result result, com.shimeta.mcp.NavigationTurn.MapCard card,
                      String conversationId, int version) {
    }

    /** 工作流不借智能体运行时用的占位智能体编号前缀 */
    static final String STANDALONE = "wf:";

    /** kind：platform / mcp；source：MCP 服务名 */
    public record ToolOption(String name, String label, List<String> params, String kind, String source,
                             String description) {
    }

    private final WorkflowVersionRepository versions;
    private final WorkflowExecutor executor;
    private final FaqDirectAnswerService faqs;
    private final KnowledgeBaseService knowledgeBases;
    private final AiChatService chat;
    private final ObjectMapper json = new ObjectMapper();
    private com.shimeta.workflow.WorkflowSessions sessions = new com.shimeta.workflow.WorkflowSessions();

    private com.shimeta.workflow.WorkflowResources resources;
    private com.shimeta.workflow.WorkflowRecordRepository workflows;
    private com.shimeta.repository.UserRepository users;

    private com.shimeta.workflow.WorkflowRunService runLog;

    @Autowired
    void setRunLog(com.shimeta.workflow.WorkflowRunService runLog) {
        this.runLog = runLog;
    }

    private com.shimeta.service.entity.KnowledgeEntityService entities;
    private com.shimeta.workflow.HandoffNotifier handoffs;

    @Autowired(required = false)
    void setEntities(@Lazy com.shimeta.service.entity.KnowledgeEntityService entities) {
        this.entities = entities;
    }

    @Autowired(required = false)
    void setHandoffs(com.shimeta.workflow.HandoffNotifier handoffs) {
        this.handoffs = handoffs;
    }

    private com.shimeta.workflow.WorkflowEnvService envs;
    private com.shimeta.workflow.WorkflowHttp http;

    @Autowired(required = false)
    void setHttp(com.shimeta.workflow.WorkflowEnvService envs, com.shimeta.workflow.WorkflowHttp http) {
        this.envs = envs;
        this.http = http;
    }

    @Autowired
    void setSessions(com.shimeta.workflow.WorkflowSessions sessions) {
        this.sessions = sessions;
    }

    @Autowired
    void setResources(com.shimeta.workflow.WorkflowResources resources,
                      com.shimeta.workflow.WorkflowRecordRepository workflows,
                      com.shimeta.repository.UserRepository users) {
        this.resources = resources;
        this.workflows = workflows;
        this.users = users;
    }

    @Autowired
    public WorkflowChatService(WorkflowVersionRepository versions, WorkflowExecutor executor,
                               @Autowired(required = false) FaqDirectAnswerService faqs,
                               KnowledgeBaseService knowledgeBases, @Lazy AiChatService chat) {
        this.versions = versions;
        this.executor = executor;
        this.faqs = faqs;
        this.knowledgeBases = knowledgeBases;
        this.chat = chat;
    }

    /**
     * 执行线上版本的一轮对话。按工作流负责人的权限用知识库；会话变量按版本、用户、会话和终端隔离。
     *
     * @param sink 非空时推送回答文字
     */
    public Run run(String workflowId, ChatRequest request, AiChatService.StreamSink sink) {
        var record = workflows.findById(workflowId)
                .orElseThrow(() -> new WorkflowException(HttpStatus.NOT_FOUND, "工作流不存在"));
        if (!com.shimeta.workflow.WorkflowRecord.ONLINE.equals(record.getReleaseState())) {
            throw new WorkflowException(HttpStatus.CONFLICT, "工作流没有上线");
        }
        var user = users.findById(record.getOwnerId()).orElse(null);
        CurrentActor owner = user == null ? null : new CurrentActor(user.getId(), user.getUsername(),
                com.shimeta.model.UserRole.fromRaw(user.getRole()));
        Agent agent = new Agent();
        agent.setId(STANDALONE + workflowId);
        agent.setName(record.getName());
        if (request.getConversationId() == null || request.getConversationId().isBlank()) {
            if (request.getNewConversationId() == null) {
                request.setNewConversationId(AgentConversationService.newConversationId());
            }
        } else {
            request.setNewConversationId(request.getConversationId().trim());
        }
        // 灰度：一部分会话走另一个版本
        String versionId = record.getOnlineVersionId();
        var rule = releaseRules == null ? null : releaseRules.findById(workflowId).orElse(null);
        if (rule != null && rule.useCanary(request.getChannel() == null ? "api" : request.getChannel(),
                request.getNewConversationId()) && versions.existsById(rule.getCanaryVersionId())) {
            versionId = rule.getCanaryVersionId();
        }
        WorkflowVersion version = versions.findById(versionId)
                .orElseThrow(() -> new IllegalStateException("上线版本不存在，请重新上线"));
        WorkflowDefinition definition;
        try {
            definition = json.readValue(version.getDefinition(), WorkflowDefinition.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("上线版本数据损坏", e);
        }
        boolean[] streamed = {false};
        java.util.function.Consumer<String> push = sink == null ? null : text -> {
            streamed[0] = true;
            sink.onDelta(text);
        };
        try (var navigation = new com.shimeta.mcp.NavigationTurn(request.getNavigationBinding())) {
            WorkflowExecutor.Services services = services(agent, request, sink, "v" + version.getVersionNo(), owner);
            WorkflowExecutor.Result result = logged(workflowId, version.getVersionNo(), request.getChannel(), request,
                    sink, () -> runTurn(definition, request.getMessage(), terminalInputs(definition, request), services,
                            push, sessionKey(agent, request, "v" + version.getVersionNo())));
            if (sink != null && !streamed[0] && !sink.cancelled() && result.reply() != null) {
                sink.onDelta(result.reply());
            }
            return new Run(result, navigation.card(), request.getNewConversationId(), version.getVersionNo());
        }
    }

    /** 页面试运行：按节点自己选的知识库、模型和工具实际执行；不写会话、不记统计 */
    public WorkflowExecutor.Result debug(CurrentActor actor, String workflowId, WorkflowDefinition definition,
                                         String message, Map<String, Object> inputs, boolean realTools, String session) {
        return debug(actor, workflowId, definition, message, inputs, realTools, session, null);
    }

    /** history 是试运行抽屉里前几轮对话，只给大模型节点参考 */
    public WorkflowExecutor.Result debug(CurrentActor actor, String workflowId, WorkflowDefinition definition,
                                         String message, Map<String, Object> inputs, boolean realTools, String session,
                                         List<com.shimeta.model.ChatMessage> history) {
        return debug(actor, workflowId, definition, message, inputs, realTools, session, history, null);
    }

    /** sink 不为空时，最后一步模型回答边生成边回传 */
    public WorkflowExecutor.Result debug(CurrentActor actor, String workflowId, WorkflowDefinition definition,
                                         String message, Map<String, Object> inputs, boolean realTools, String session,
                                         List<com.shimeta.model.ChatMessage> history, AiChatService.StreamSink sink) {
        List<com.shimeta.model.ChatMessage> recent = history == null ? List.of()
                : history.subList(Math.max(0, history.size() - 20), history.size());
        ChatRequest logRequest = new ChatRequest();
        logRequest.setMessage(message);
        logRequest.setAccount(actor.getUsername());
        java.util.function.Consumer<String> push = sink == null ? null : sink::onDelta;
        String key = STANDALONE + workflowId + "|debug-pause|" + actor.getUsername() + "|" + session;
        return standalone(actor, workflowId, message, inputs, realTools, session, recent, sink,
                services -> logged(workflowId, null, "debug", logRequest, sink,
                        () -> runTurn(definition, message, inputs, services, push, key)));
    }

    private static final String PAUSE = "__pause";

    /** 上一轮停在「选项」节点时，这句话选中了就从那里接着走，否则当新问题从头走 */
    private WorkflowExecutor.Result runTurn(WorkflowDefinition definition, String message, Map<String, Object> inputs,
                                            WorkflowExecutor.Services services, java.util.function.Consumer<String> push,
                                            String key) {
        WorkflowExecutor.Result result = null;
        if (sessions.read(key).get(PAUSE) instanceof Map<?, ?> state) {
            sessions.write(key, PAUSE, null, 1);
            var node = definition.nodes().stream()
                    .filter(n -> n.id().equals(state.get("node")) && WorkflowDefinition.OPTIONS.equals(n.type()))
                    .findFirst().orElse(null);
            String port = node == null ? null : WorkflowExecutor.chosenPort(node, message);
            if (port != null) {
                Map<String, Object> saved = new java.util.HashMap<>();
                if (state.get("variables") instanceof Map<?, ?> v) {
                    v.forEach((k, value) -> saved.put(String.valueOf(k), value));
                }
                String label = WorkflowExecutor.chosenLabel(node, port);
                result = executor.resume(definition, state.get("message") + "（" + label + "）", inputs, services, push,
                        new WorkflowExecutor.Resume(node.id(), port, saved));
            }
        }
        if (result == null) {
            result = executor.execute(definition, message, inputs, services, push);
        }
        if (result.pause() != null) {
            sessions.write(key, PAUSE, Map.of("node", result.pause().nodeId(), "message", result.pause().message(),
                    "variables", compact(result.pause().variables())), 10);
        }
        return result;
    }

    /** 会话里一个值最多 8 KB，太长的变量不记 */
    private static Map<String, Object> compact(Map<String, Object> variables) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        int size = 0;
        for (var e : variables.entrySet()) {
            int length = String.valueOf(e.getValue()).length();
            if (length <= 1500 && size + length <= 5000 && !e.getKey().startsWith(WorkflowDefinition.SESSION + ".")) {
                out.put(e.getKey(), e.getValue());
                size += length + e.getKey().length();
            }
        }
        return out;
    }

    /** 执行并记一条运行记录；页面试运行的版本号为空 */
    private WorkflowExecutor.Result logged(String workflowId, Integer versionNo, String channel, ChatRequest request,
                                           AiChatService.StreamSink sink,
                                           java.util.function.Supplier<WorkflowExecutor.Result> run) {
        if (runLog == null) {
            return run.get();
        }
        var startedAt = java.time.LocalDateTime.now();
        long began = System.currentTimeMillis();
        WorkflowExecutor.Result result = null;
        String failure = "执行失败";
        try {
            result = run.get();
            failure = null;
            return result;
        } catch (RuntimeException e) {
            failure = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw e;
        } finally {
            runLog.record(new com.shimeta.workflow.WorkflowRunService.Entry(workflowId, versionNo, channel,
                    request.getNewConversationId(), request.getAccount(), request.getMessage(), result, failure,
                    sink != null && sink.cancelled(), System.currentTimeMillis() - began, startedAt, request.getMessageId()));
        }
    }

    private com.shimeta.workflow.WorkflowAccess access;

    @Autowired(required = false)
    void setAccess(com.shimeta.workflow.WorkflowAccess access) {
        this.access = access;
    }

    private com.shimeta.workflow.WorkflowReleaseRuleRepository releaseRules;

    @Autowired(required = false)
    void setReleaseRules(com.shimeta.workflow.WorkflowReleaseRuleRepository releaseRules) {
        this.releaseRules = releaseRules;
    }

    /** 评测：工具和 HTTP 走模拟结果，不写会话和运行记录 */
    public WorkflowExecutor.Result evaluate(CurrentActor actor, String workflowId, WorkflowDefinition definition,
                                            String message) {
        return standalone(actor, workflowId, message, Map.of(), false, null, List.of(), null,
                services -> executor.execute(definition, message, Map.of(), services, null));
    }

    /** 单节点调试。和整图调试用同一套权限、模拟工具规则 */
    public WorkflowExecutor.NodeRun debugNode(CurrentActor actor, String workflowId, WorkflowDefinition definition,
                                              String nodeId, String message, Map<String, Object> inputs,
                                              Map<String, Object> variables, boolean realTools, String session) {
        return standalone(actor, workflowId, message, inputs, realTools, session, List.of(), null,
                services -> executor.runNode(definition, nodeId, message, inputs, variables, services));
    }

    private <T> T standalone(CurrentActor actor, String workflowId, String message, Map<String, Object> inputs,
                             boolean realTools, String session, List<com.shimeta.model.ChatMessage> history,
                             AiChatService.StreamSink sink, java.util.function.Function<WorkflowExecutor.Services, T> run) {
        Agent agent = new Agent();
        agent.setId(STANDALONE + workflowId);
        agent.setName("工作流试运行");
        ChatRequest request = new ChatRequest();
        request.setAgentId(agent.getId());
        request.setMessage(message);
        request.setInputs(inputs);
        request.setHistory(history);
        request.setAccount(actor.getUsername());
        // 编辑器每次打开用一个试运行会话号，多轮之间的会话变量靠它接上
        request.setNewConversationId(session != null && session.matches("[A-Za-z0-9_-]{8,64}")
                ? session : AgentConversationService.newConversationId());
        // 协作者试运行时，知识库权限按负责人算
        CurrentActor resourceActor = access == null ? actor
                : access.resourceActor(actor, workflows.findById(workflowId).orElse(null));
        WorkflowExecutor.Services services = services(agent, request, sink, "debug", resourceActor);
        if (!realTools) {
            return run.apply(simulated(services));
        }
        try (var navigation = new com.shimeta.mcp.NavigationTurn()) {
            return run.apply(services);
        }
    }

    /** 试运行默认不真的调用工具和问路服务 */
    private static WorkflowExecutor.Services simulated(WorkflowExecutor.Services real) {
        return new WorkflowExecutor.Services() {
            @Override
            public WorkflowExecutor.FaqResult faq(String query) {
                return real.faq(query);
            }

            @Override
            public WorkflowExecutor.Retrieved retrieve(String query) {
                return real.retrieve(query);
            }

            @Override
            public WorkflowExecutor.FaqResult faq(com.shimeta.workflow.WorkflowDefinition.Node node, String query) {
                return real.faq(node, query);
            }

            @Override
            public WorkflowExecutor.Retrieved retrieve(com.shimeta.workflow.WorkflowDefinition.Node node, String query) {
                return real.retrieve(node, query);
            }

            @Override
            public WorkflowExecutor.Generation generate(WorkflowExecutor.LlmCall call) {
                return real.generate(call);
            }

            @Override
            public WorkflowExecutor.ToolResult tool(String function, Map<String, Object> arguments) {
                return new WorkflowExecutor.ToolResult("（模拟结果，没有真的调用 " + function + "）", false);
            }

            @Override
            public Map<String, Object> session() {
                return real.session();
            }

            @Override
            public WorkflowExecutor.FaqResult entity(com.shimeta.workflow.WorkflowDefinition.Node node, String query) {
                return real.entity(node, query);
            }

            @Override
            public WorkflowExecutor.ToolResult http(com.shimeta.workflow.WorkflowDefinition.Node node,
                                                    Map<String, Object> variables) {
                return new WorkflowExecutor.ToolResult("（模拟：没有真的发请求）", false);
            }

            @Override
            public Map<String, String> env() {
                return real.env();
            }

            @Override
            public boolean hasHistory() {
                return real.hasHistory();
            }

            @Override
            public void remember(String name, Object value, int minutes) {
                real.remember(name, value, minutes);
            }

        };
    }

    private List<String> nodeKnowledge(com.shimeta.workflow.WorkflowDefinition.Node node, CurrentActor actor) {
        List<String> ids = node == null ? List.of() : com.shimeta.workflow.WorkflowResources.knowledgeBaseIds(node);
        if (ids.isEmpty()) {
            throw new IllegalStateException("这个节点还没选知识库");
        }
        if (resources != null) {
            resources.requireKnowledgeBases(actor, ids);
        }
        return ids;
    }

    /**
     * @param sink  调用方的推送出口；节点内部的模型调用要靠它判断调用方是否断开
     * @param actor 用这个账号检查知识库权限
     */
    private WorkflowExecutor.Services services(Agent agent, ChatRequest request, AiChatService.StreamSink sink,
                                               String scope, CurrentActor actor) {
        com.shimeta.workflow.WorkflowEnvService.Env env = envs == null ? com.shimeta.workflow.WorkflowEnvService.Env.EMPTY
                : envs.env(agent.getId().substring(STANDALONE.length()));
        return new WorkflowExecutor.Services() {
            @Override
            public WorkflowExecutor.ToolResult http(com.shimeta.workflow.WorkflowDefinition.Node node,
                                                    Map<String, Object> variables) {
                if (http == null) {
                    throw new IllegalStateException("HTTP 请求不可用");
                }
                return http.call(node.config(), variables, env);
            }

            @Override
            public Map<String, String> env() {
                return env.plain();
            }

            @Override
            public WorkflowExecutor.FaqResult faq(String query) {
                return faq((com.shimeta.workflow.WorkflowDefinition.Node) null, query);
            }

            @Override
            public WorkflowExecutor.FaqResult faq(com.shimeta.workflow.WorkflowDefinition.Node node, String query) {
                List<String> ids = nodeKnowledge(node, actor);
                if (faqs == null) {
                    throw new IllegalStateException("FAQ 匹配不可用");
                }
                Double threshold = node == null ? null
                        : com.shimeta.workflow.WorkflowResources.threshold(node.config());
                FaqDirectAnswerService.Outcome outcome = faqs.match(ids, query,
                        threshold != null ? threshold : FaqDirectSettings.resolve(agent, null).threshold());
                if (!outcome.hit()) {
                    // 没能完整匹配（向量还在后台计算、向量调用失败等）和普通对话一样按没命中继续查知识库，不当成服务故障
                    return new WorkflowExecutor.FaqResult(null, outcome.reason());
                }
                FaqDirectAnswerService.Match m = outcome.match();
                return new WorkflowExecutor.FaqResult(new WorkflowExecutor.FaqAnswer(m.faq().getAnswer().strip(),
                        m.images(), m.videos(), m.faq().getId(), "命中「" + m.faq().getQuestion() + "」"), null);
            }

            @Override
            public WorkflowExecutor.Retrieved retrieve(String query) {
                return retrieve((com.shimeta.workflow.WorkflowDefinition.Node) null, query);
            }

            @Override
            public WorkflowExecutor.Retrieved retrieve(com.shimeta.workflow.WorkflowDefinition.Node node, String query) {
                List<String> ids = nodeKnowledge(node, actor);
                KnowledgeBaseService.RetrievalContext context = knowledgeBases.buildRetrieval(ids, query);
                if (context == null || context.noEvidence()) {
                    return new WorkflowExecutor.Retrieved(null, List.of(), List.of());
                }
                return new WorkflowExecutor.Retrieved(context.text(),
                        context.faqImages() == null ? List.of() : context.faqImages(),
                        context.faqVideos() == null ? List.of() : context.faqVideos(),
                        context.figures() == null ? List.of() : context.figures());
            }

            @Override
            public WorkflowExecutor.Generation generate(WorkflowExecutor.LlmCall call) {
                return chat.generateForWorkflow(agent, request, call, sink);
            }

            @Override
            public WorkflowExecutor.ToolResult tool(String function, Map<String, Object> arguments) {
                return callTool(agent, request, function, arguments);
            }

            @Override
            public Map<String, Object> session() {
                Map<String, Object> values = sessions.read(sessionKey(agent, request, scope));
                values.remove(PAUSE);
                return values;
            }

            @Override
            public boolean hasHistory() {
                return request.getHistory() != null && !request.getHistory().isEmpty();
            }

            @Override
            public WorkflowExecutor.FaqResult entity(com.shimeta.workflow.WorkflowDefinition.Node node, String query) {
                List<String> ids = nodeKnowledge(node, actor);
                if (entities == null) {
                    throw new IllegalStateException("实体查询不可用");
                }
                var answer = entities.answer(ids, query);
                var r = answer == null ? null : answer.result();
                if (!AiChatService.shouldAnswerDirectly(Agent.ENTITY_DIRECT, r, query)) {
                    return new WorkflowExecutor.FaqResult(null, null);
                }
                var direct = com.shimeta.service.entity.EntityQuery.direct(r);
                return new WorkflowExecutor.FaqResult(new WorkflowExecutor.FaqAnswer(direct.text(), List.of(), List.of(),
                        null, "名单里查到 " + r.confirmed().size() + " 项"), null);
            }

            @Override
            public void handoff(com.shimeta.workflow.WorkflowDefinition.Node node, String question) {
                if (handoffs != null && node.config().get("webhook") instanceof String url && !url.isBlank()) {
                    handoffs.send(url, agent.getName(), request.getChannel(), request.getAccount(), question);
                }
            }

            @Override
            public void remember(String name, Object value, int minutes) {
                sessions.write(sessionKey(agent, request, scope), name, value, minutes);
            }
        };
    }

    private WorkflowExecutor.ToolResult callTool(Agent agent, ChatRequest request, String function,
                                                 Map<String, Object> arguments) {
        var turn = com.shimeta.mcp.NavigationTurn.current();
        Map<?, ?> before = turn == null ? null : turn.data();
        String text = chat.callWorkflowTool(agent, request, function, arguments);
        boolean failed = com.shimeta.tool.AgentToolRegistry.isFailure(text);
        // 问路类工具的原文是写给模型的，有结构化结果时只取其中的播报语
        Map<?, ?> data = turn == null ? null : turn.data();
        if (!failed && data != null && data != before && data.get("speak") instanceof String speak && !speak.isBlank()) {
            text = speak;
        }
        Map<?, ?> structured = data != null && data != before ? data : asObject(text);
        return new WorkflowExecutor.ToolResult(text, failed, failed ? null : structured);
    }

    private Map<?, ?> asObject(String text) {
        if (text == null || !text.strip().startsWith("{")) {
            return null;
        }
        try {
            return json.readValue(text, Map.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    public List<ToolOption> toolOptions() {
        return chat.workflowToolOptions();
    }

    /** 会话变量按智能体、版本、用户、会话和设备隔离 */
    private String sessionKey(Agent agent, ChatRequest request, String scope) {
        String conversation = request.getConversationId();
        if (conversation == null || conversation.isBlank()) {
            if (request.getNewConversationId() == null) {
                request.setNewConversationId(AgentConversationService.newConversationId());
            }
            conversation = request.getNewConversationId();
        }
        var binding = request.getNavigationBinding();
        Object input = request.getInputs() == null ? null : request.getInputs().get("nav_device");
        String device = binding != null ? binding.device() + "|" + binding.session() + "|" + input : String.valueOf(input);
        return agent.getId() + "|" + scope + "|" + device + "|" + request.getAccount() + "|" + conversation.trim();
    }

    /** 标了「来自终端凭证」的输入由凭证决定：有凭证绑定时覆盖客户端传的值 */
    public static Map<String, Object> terminalInputs(WorkflowDefinition definition, ChatRequest request) {
        var binding = request.getNavigationBinding();
        // 只有凭证锁定了设备时才覆盖；没锁定的凭证由调用方传
        if (binding == null || binding.device() == null) {
            return request.getInputs();
        }
        Map<String, Object> inputs = request.getInputs() == null ? new java.util.LinkedHashMap<>()
                : new java.util.LinkedHashMap<String, Object>(request.getInputs());
        for (var node : definition.nodes()) {
            if (!WorkflowDefinition.START.equals(node.type()) || !(node.config().get("inputs") instanceof List<?> declared)) {
                continue;
            }
            for (Object o : declared) {
                if (o instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("fromTerminal"))) {
                    inputs.put(String.valueOf(m.get("name")), binding.device());
                }
            }
        }
        return inputs;
    }
}
