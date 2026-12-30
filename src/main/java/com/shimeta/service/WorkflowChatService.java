package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.FaqDirectSettings;
import com.shimeta.security.CurrentActor;
import com.shimeta.workflow.WorkflowBinding;
import com.shimeta.workflow.WorkflowBindingRepository;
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
import java.util.Optional;

/** 工作流和平台能力之间的适配：找线上版本，给执行器提供 FAQ、检索和模型调用。 */
@Service
public class WorkflowChatService {

    /** 绑定的线上版本 */
    public record Online(WorkflowDefinition definition, int version, String workflowId) {
        public Online(WorkflowDefinition definition, int version) {
            this(definition, version, null);
        }
    }

    /** 工作流不借智能体运行时用的占位智能体编号前缀 */
    static final String STANDALONE = "wf:";

    public record ToolOption(String name, String label, List<String> params) {
    }

    private final WorkflowBindingRepository bindings;
    private final WorkflowVersionRepository versions;
    private final WorkflowExecutor executor;
    private final FaqDirectAnswerService faqs;
    private final KnowledgeBaseService knowledgeBases;
    private final AiChatService chat;
    private final AgentService agents;
    private final ResourceAuthorizationService authorization;
    private final ObjectMapper json = new ObjectMapper();
    private com.shimeta.workflow.WorkflowSessions sessions = new com.shimeta.workflow.WorkflowSessions();

    private com.shimeta.workflow.WorkflowResources resources;
    private com.shimeta.workflow.WorkflowRecordRepository workflows;
    private com.shimeta.repository.UserRepository users;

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
    public WorkflowChatService(WorkflowBindingRepository bindings, WorkflowVersionRepository versions,
                               WorkflowExecutor executor, @Autowired(required = false) FaqDirectAnswerService faqs,
                               KnowledgeBaseService knowledgeBases, @Lazy AiChatService chat, AgentService agents,
                               ResourceAuthorizationService authorization) {
        this.bindings = bindings;
        this.versions = versions;
        this.executor = executor;
        this.faqs = faqs;
        this.knowledgeBases = knowledgeBases;
        this.chat = chat;
        this.agents = agents;
        this.authorization = authorization;
    }

    /** 没绑定返回空（普通智能体）；绑定了但版本读不到时直接失败，不悄悄走普通回答 */
    public Optional<Online> online(String agentId) {
        WorkflowBinding binding = bindings.findById(agentId).orElse(null);
        if (binding == null) {
            return Optional.empty();
        }
        WorkflowVersion version = versions.findById(binding.getOnlineVersionId())
                .orElseThrow(() -> new IllegalStateException("工作流版本不存在，请到工作流里重新绑定"));
        try {
            return Optional.of(new Online(json.readValue(version.getDefinition(), WorkflowDefinition.class),
                    version.getVersionNo(), version.getWorkflowId()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("工作流版本内容损坏", e);
        }
    }

    public WorkflowExecutor.Result run(WorkflowDefinition definition, String message, Map<String, Object> inputs,
                                       WorkflowExecutor.Services services, java.util.function.Consumer<String> sink) {
        return executor.execute(definition, message, inputs, services, sink);
    }

    /** 页面试运行：按节点自己选的知识库、模型和工具实际执行；不写会话、不记统计 */
    public WorkflowExecutor.Result debug(CurrentActor actor, String workflowId, WorkflowDefinition definition,
                                         String message, Map<String, Object> inputs, boolean realTools, String session) {
        return standalone(actor, workflowId, message, inputs, realTools, session,
                services -> executor.execute(definition, message, inputs, services, null));
    }

    /** 单节点调试。和整图调试用同一套权限、模拟工具规则 */
    public WorkflowExecutor.NodeRun debugNode(CurrentActor actor, String workflowId, WorkflowDefinition definition,
                                              String nodeId, String message, Map<String, Object> inputs,
                                              Map<String, Object> variables, boolean realTools, String session) {
        return standalone(actor, workflowId, message, inputs, realTools, session,
                services -> executor.runNode(definition, nodeId, message, inputs, variables, services));
    }

    private <T> T standalone(CurrentActor actor, String workflowId, String message, Map<String, Object> inputs,
                             boolean realTools, String session,
                             java.util.function.Function<WorkflowExecutor.Services, T> run) {
        Agent agent = new Agent();
        agent.setId(STANDALONE + workflowId);
        agent.setName("工作流试运行");
        ChatRequest request = new ChatRequest();
        request.setAgentId(agent.getId());
        request.setMessage(message);
        request.setInputs(inputs);
        request.setAccount(actor.getUsername());
        // 编辑器每次打开用一个试运行会话号，多轮之间的会话变量靠它接上
        request.setNewConversationId(session != null && session.matches("[A-Za-z0-9_-]{8,64}")
                ? session : AgentConversationService.newConversationId());
        WorkflowExecutor.Services services = services(agent, request, List.of(), null, "debug", actor);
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
            public void remember(String name, Object value, int minutes) {
                real.remember(name, value, minutes);
            }

        };
    }

    /** @param sink 调用方的推送出口；节点内部的模型调用要用它判断调用方是否断开 */
    public WorkflowExecutor.Services services(Agent agent, ChatRequest request, List<String> knowledgeBaseIds,
                                              AiChatService.StreamSink sink, String scope) {
        return services(agent, request, knowledgeBaseIds, sink, scope, null);
    }

    /** 按节点选的知识库查时，用这个账号检查权限；空表示用工作流负责人 */
    private List<String> nodeKnowledge(com.shimeta.workflow.WorkflowDefinition.Node node, CurrentActor actor,
                                       Agent agent, List<String> fallback) {
        List<String> ids = node == null ? List.of() : com.shimeta.workflow.WorkflowResources.knowledgeBaseIds(node);
        if (ids.isEmpty()) {
            if (agent.getId().startsWith(STANDALONE)) {
                throw new IllegalStateException("这个节点还没选知识库");
            }
            return fallback == null ? List.of() : fallback;
        }
        if (resources != null) {
            resources.requireKnowledgeBases(actor != null ? actor : owner(agent.getId()), ids);
        }
        return ids;
    }

    private CurrentActor owner(String agentId) {
        var binding = bindings.findById(agentId).orElse(null);
        var record = binding == null || workflows == null ? null : workflows.findById(binding.getWorkflowId()).orElse(null);
        var user = record == null || users == null ? null : users.findById(record.getOwnerId()).orElse(null);
        return user == null ? null : new CurrentActor(user.getId(), user.getUsername(), com.shimeta.model.UserRole.fromRaw(user.getRole()));
    }

    private WorkflowExecutor.Services services(Agent agent, ChatRequest request, List<String> knowledgeBaseIds,
                                               AiChatService.StreamSink sink, String scope, CurrentActor actor) {
        return new WorkflowExecutor.Services() {
            @Override
            public WorkflowExecutor.FaqResult faq(String query) {
                return faq((com.shimeta.workflow.WorkflowDefinition.Node) null, query);
            }

            @Override
            public WorkflowExecutor.FaqResult faq(com.shimeta.workflow.WorkflowDefinition.Node node, String query) {
                List<String> ids = nodeKnowledge(node, actor, agent, knowledgeBaseIds);
                if (ids.isEmpty()) {
                    return new WorkflowExecutor.FaqResult(null, "本轮不查知识库");
                }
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
                List<String> ids = nodeKnowledge(node, actor, agent, knowledgeBaseIds);
                if (ids.isEmpty()) {
                    return new WorkflowExecutor.Retrieved(null, List.of(), List.of());
                }
                KnowledgeBaseService.RetrievalContext context = knowledgeBases.buildRetrieval(ids, query);
                if (context == null || context.noEvidence()) {
                    return new WorkflowExecutor.Retrieved(null, List.of(), List.of());
                }
                return new WorkflowExecutor.Retrieved(context.text(),
                        context.faqImages() == null ? List.of() : context.faqImages(),
                        context.faqVideos() == null ? List.of() : context.faqVideos());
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
                return sessions.read(sessionKey(agent, request, scope));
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
        Object device = binding != null ? binding.device() + "|" + binding.session()
                : request.getInputs() == null ? null : request.getInputs().get("nav_device");
        return agent.getId() + "|" + scope + "|" + device + "|" + request.getAccount() + "|" + conversation.trim();
    }

    /** 标了「来自终端凭证」的输入由凭证决定：有凭证绑定时覆盖客户端传的值 */
    public static Map<String, Object> terminalInputs(WorkflowDefinition definition, ChatRequest request) {
        var binding = request.getNavigationBinding();
        if (binding == null) {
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
                    if (binding.device() == null) {
                        inputs.remove(String.valueOf(m.get("name")));
                    } else {
                        inputs.put(String.valueOf(m.get("name")), binding.device());
                    }
                }
            }
        }
        return inputs;
    }
}
