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
    private final WorkflowCandidates candidates = new WorkflowCandidates();

    private com.shimeta.workflow.WorkflowResources resources;
    private com.shimeta.workflow.WorkflowRecordRepository workflows;
    private com.shimeta.repository.UserRepository users;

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
                                         String message, Map<String, Object> inputs, boolean realTools) {
        return standalone(actor, workflowId, message, inputs, realTools,
                services -> executor.execute(definition, message, inputs, services, null));
    }

    /** 单节点调试。和整图调试用同一套权限、模拟工具规则 */
    public WorkflowExecutor.NodeRun debugNode(CurrentActor actor, String workflowId, WorkflowDefinition definition,
                                              String nodeId, String message, Map<String, Object> inputs,
                                              Map<String, Object> variables, boolean realTools) {
        return standalone(actor, workflowId, message, inputs, realTools,
                services -> executor.runNode(definition, nodeId, message, inputs, variables, services));
    }

    private <T> T standalone(CurrentActor actor, String workflowId, String message, Map<String, Object> inputs,
                             boolean realTools, java.util.function.Function<WorkflowExecutor.Services, T> run) {
        Agent agent = new Agent();
        agent.setId(STANDALONE + workflowId);
        agent.setName("工作流试运行");
        ChatRequest request = new ChatRequest();
        request.setAgentId(agent.getId());
        request.setMessage(message);
        request.setInputs(inputs);
        request.setAccount(actor.getUsername());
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
            public WorkflowExecutor.NavResult navigate(String function, boolean select, String message) {
                return select ? new WorkflowExecutor.NavResult("none", null, "模拟：没有上一轮候选")
                        : new WorkflowExecutor.NavResult("route", "（模拟）路线已规划。", "模拟，没有真的调用 " + function);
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
            public WorkflowExecutor.NavResult navigate(String function, boolean select, String message) {
                return navigateStep(agent, request, scope, function, select, message);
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

    /** 调用问路工具并按结构化结果归类。不从自然语言猜成功与否，没有核对过的路线不发地图 */
    private WorkflowExecutor.NavResult navigateStep(Agent agent, ChatRequest request, String scope, String function,
                                                    boolean select, String message) {
        var binding = request.getNavigationBinding();
        String conversation = request.getConversationId();
        if (conversation == null || conversation.isBlank()) {
            if (request.getNewConversationId() == null) {
                request.setNewConversationId(AgentConversationService.newConversationId());
            }
            conversation = request.getNewConversationId();
        }
        String key = agent.getId() + "|" + scope + "|" + (binding == null ? "" : binding.device() + "|" + binding.session())
                + "|" + request.getInputs() + "|" + request.getAccount() + "|" + conversation.trim();
        Map<String, Object> arguments;
        if (select) {
            int index = WorkflowCandidates.choice(message);
            int count = candidates.count(key);
            if (index < 0 || index >= count) {
                return new WorkflowExecutor.NavResult("none", null, count == 0 ? "没有上一轮候选" : "不是在选候选");
            }
            arguments = Map.of("index", index);
        } else {
            arguments = Map.of("text", message);
        }
        // 不借智能体时，设备号来自开始节点的输入
        Object device = request.getInputs() == null ? null : request.getInputs().get("nav_device");
        if (agent.getId().startsWith(STANDALONE) && device != null && !String.valueOf(device).isBlank()) {
            var withDevice = new java.util.LinkedHashMap<String, Object>(arguments);
            withDevice.put("device_id", String.valueOf(device));
            arguments = withDevice;
        }
        candidates.remove(key);
        var turn = com.shimeta.mcp.NavigationTurn.current();
        if (turn == null) {
            throw new IllegalStateException("当前入口不支持问路");
        }
        String text = chat.callWorkflowTool(agent, request, function, arguments);
        boolean failed = com.shimeta.tool.AgentToolRegistry.isFailure(text);
        Map<?, ?> data = turn.data();
        if (failed || data == null) {
            return new WorkflowExecutor.NavResult("error", "问路服务暂时不可用，请稍后再试。",
                    failed ? text : "问路服务没有返回结构化结果");
        }
        String speak = data.get("speak") instanceof String s ? s : "";
        if (turn.card() != null) {
            String reply = speak.isBlank() ? "已为你规划去" + turn.card().destination() + "的路线。" + turn.card().summary() : speak;
            return new WorkflowExecutor.NavResult("route", reply, "到 " + turn.card().destination());
        }
        if ("disambiguate".equals(data.get("state")) && data.get("options") instanceof List<?> options && !options.isEmpty()) {
            StringBuilder reply = new StringBuilder("找到几个地点：");
            int i = 0;
            for (Object o : options) {
                if (o instanceof Map<?, ?> option) {
                    reply.append(++i).append(". ").append(option.get("name"));
                    for (String field : new String[]{"floor", "unit"}) {
                        if (option.get(field) != null && !String.valueOf(option.get(field)).isBlank()) {
                            reply.append(' ').append(option.get(field));
                        }
                    }
                    reply.append("；");
                }
            }
            candidates.put(key, i, function);
            reply.append("请说要去第几个。");
            return new WorkflowExecutor.NavResult("candidates", reply.toString(), i + " 个候选");
        }
        if ("NOT_FOUND".equals(data.get("code"))) {
            return new WorkflowExecutor.NavResult("notfound",
                    speak.isBlank() ? "没有找到这个目的地，请核对店名或咨询服务台。" : speak, "没找到");
        }
        return new WorkflowExecutor.NavResult("error", speak.isBlank() ? "没有拿到路线，请再说一次目的地。" : speak,
                "状态 " + data.get("state"));
    }
}