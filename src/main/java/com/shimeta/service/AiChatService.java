package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversation;
import com.shimeta.model.ChatGeneration;
import com.shimeta.model.ChatMessage;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.ChatResponse;
import com.shimeta.trace.ChatTrace;
import com.shimeta.trace.ChatTraceContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.List;
import java.util.Locale;

@Service
public class AiChatService {

    private static final Logger log = LoggerFactory.getLogger(AiChatService.class);

    private final AgentService agentService;
    private final AgentConversationService conversationService;
    private final LlmGatewayService gatewayService;
    private final OpenAiCompatibleClient openAiClient;
    private final CustomHttpLlmClient customHttpClient;
    private final ChatClient chatClient;
    private final com.shimeta.tool.AgentToolRegistry toolRegistry;
    private final AgentToolSecretService toolSecretService;
    private final PlatformToolService platformToolService;
    /** 平台设置（单次回答最多调用工具轮数）；setter 注入，单元测试里可以不提供 */
    private PlatformSettingService platformSettingService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPlatformSettingService(PlatformSettingService platformSettingService) {
        this.platformSettingService = platformSettingService;
    }

    private int maxToolRounds() {
        return platformSettingService != null ? platformSettingService.maxToolRounds() : OpenAiCompatibleClient.DEFAULT_MAX_TOOL_ROUNDS;
    }
    private final KnowledgeBaseService knowledgeBaseService;
    private final ResourceAuthorizationService resourceAuthorizationService;

    /** 按需看图（M3）；测试里手工构造本类时为空，不看图 */
    private com.shimeta.service.figure.VisionAnswerService visionAnswerService;

    @Autowired(required = false)
    public void setVisionAnswerService(com.shimeta.service.figure.VisionAnswerService visionAnswerService) {
        this.visionAnswerService = visionAnswerService;
    }

    public AiChatService(AgentService agentService,
                         AgentConversationService conversationService,
                         LlmGatewayService gatewayService,
                         OpenAiCompatibleClient openAiClient,
                         CustomHttpLlmClient customHttpClient,
                         com.shimeta.tool.AgentToolRegistry toolRegistry,
                         AgentToolSecretService toolSecretService,
                         PlatformToolService platformToolService,
                         KnowledgeBaseService knowledgeBaseService,
                         ResourceAuthorizationService resourceAuthorizationService,
                         @Autowired(required = false) ChatModel chatModel) {
        this.agentService = agentService;
        this.conversationService = conversationService;
        this.gatewayService = gatewayService;
        this.openAiClient = openAiClient;
        this.customHttpClient = customHttpClient;
        this.toolRegistry = toolRegistry;
        this.toolSecretService = toolSecretService;
        this.platformToolService = platformToolService;
        this.knowledgeBaseService = knowledgeBaseService;
        this.resourceAuthorizationService = resourceAuthorizationService;
        this.chatClient = (chatModel != null) ? ChatClient.builder(chatModel).build() : null;
    }

    private com.shimeta.feature.FeatureGate featureGate;

    @Autowired(required = false)
    public void setFeatureGate(com.shimeta.feature.FeatureGate featureGate) {
        this.featureGate = featureGate;
    }

    /** 调用链路里写清实际怎么检索 */
    private String knowledgeModeLabel(String mode) {
        if (Agent.KNOWLEDGE_AGENTIC.equals(mode)) {
            return "模型自主检索";
        }
        if (!Agent.KNOWLEDGE_VERIFIED.equals(mode)) {
            return "先检索后回答";
        }
        boolean on = featureGate != null && featureGate.enabled(com.shimeta.feature.FeatureGate.DEEP_RETRIEVAL);
        return on ? "深度检索" : "深度检索（专业版功能未开通，本次按先检索后回答）";
    }
    /**
     * 流式输出的接收方：模型生成的文字通过 onDelta 边生成边推送；cancelled 返回 true 时停止生成（调用方断开、输出被拦截）。
     * 走不了流式的通道（自定义 HTTP、兜底回复）不会调用 onDelta，由调用方在拿到完整回复后自行输出。
     */
    public interface StreamSink {
        void onDelta(String text);

        boolean cancelled();
    }

    /** 流式输出已经推送了部分内容后通道失败：此时不能再重试或切换降级通道（会与已推送的内容拼在一起） */
    public static class StreamInterruptedException extends RuntimeException {
        public StreamInterruptedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public ChatResponse chat(ChatRequest request) {
        return chat(request, null);
    }

    private com.shimeta.mcp.McpServerService mcpServerService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMcpServerService(com.shimeta.mcp.McpServerService mcpServerService) {
        this.mcpServerService = mcpServerService;
    }

    private WorkflowToolService workflowTools;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWorkflowTools(@org.springframework.context.annotation.Lazy WorkflowToolService workflowTools) {
        this.workflowTools = workflowTools;
    }

    private com.shimeta.skill.SkillService skillService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSkillService(com.shimeta.skill.SkillService skillService) {
        this.skillService = skillService;
    }

    static boolean isMcpToolName(String name) {
        return name != null && name.startsWith("mcp_");
    }

    /** 已路由到模型网关的通道，但通道失败或没有返回内容：消息里带具体原因，不能再回退到 Spring AI 默认客户端 */
    private static class ChannelCallException extends IllegalStateException {
        ChannelCallException(String message) {
            super(message);
        }
    }

    /** 一次智能体对话的路由情况：是否走了网关通道、是否切到了备用通道，以及拿不到用量时用的输入估算值 */
    private static class RouteTrace {
        boolean routed;
        String failoverFrom;
        int estimatedPromptTokens;
        /** 最近一次通道调用失败的原因（如模型服务返回的错误），用于告诉用户具体出了什么问题 */
        String lastError;
        /** 本次路由到的主通道名称 */
        String channel;
        /** 智能体选的通道不能用、已改用平台默认时的说明 */
        String routeNotice;
        /** 调试页按需看图草稿（为空用智能体已发布的设置） */
        Boolean visionDraft;
        Integer visionLimitDraft;
    }

    /**
     * 解析智能体这次对话的路由。没选自己的通道时和以前一样走平台默认路由；
     * 选了时按选择解析，选的通道不能用会改用平台默认并带上说明
     */
    private java.util.Optional<LlmGatewayService.AgentRoute> resolveAgentRoute(com.shimeta.model.AgentRouteChoice choice) {
        if (choice == null || !choice.isCustom()) {
            String model = choice != null ? choice.getModelName() : null;
            return gatewayService.resolveRoute(model).map(route -> new LlmGatewayService.AgentRoute(route, model, null));
        }
        return gatewayService.resolveAgentRoute(choice);
    }

    /** 通道全部失败时给用户看的说明：带上通道返回的具体原因 */
    static String channelFailureMessage(String lastError) {
        if (lastError == null || lastError.isBlank()) {
            return "模型通道调用失败，请到「模型网关」检查通道连通性或稍后重试";
        }
        String reason = lastError.length() > 300 ? lastError.substring(0, 300) + "…" : lastError;
        return "模型通道调用失败：" + reason
                + "。请到「模型网关」检查该通道；如果是输入过长，请把通道的「上下文窗口」设为模型实际支持的长度";
    }

    /** 粗略估算 Token：中日韩字符每字约 1 个，其余每 4 个字符约 1 个。只在通道没有返回用量时使用 */
    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        long cjk = text.codePoints().filter(Character::isIdeographic).count();
        long others = text.codePoints().count() - cjk;
        return (int) (cjk + (others + 3) / 4);
    }

    /** 本次对话检索命中的 FAQ 附图与视频：在拼装知识库上下文时记下，chat() 结束前取出并清空 */
    private static final ThreadLocal<List<String>> RETRIEVED_FAQ_IMAGES = new ThreadLocal<>();
    private static final ThreadLocal<List<String>> RETRIEVED_FAQ_VIDEOS = new ThreadLocal<>();
    /** 图文知识库：检索到的文档原图（随回答返回，不交给模型） */
    private static final ThreadLocal<List<com.shimeta.model.ChatAttachment>> RETRIEVED_FIGURES = new ThreadLocal<>();
    /** v2.3.0：这一轮检索时整理的结构化名单和条目名称，回答后核对用 */
    private static final ThreadLocal<com.shimeta.service.entity.KnowledgeEntityService.Answer> RETRIEVED_ENTITIES = new ThreadLocal<>();
    private static final com.fasterxml.jackson.databind.ObjectMapper TRACE_MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();
    private ConversationCompactionService compactionService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCompactionService(ConversationCompactionService compactionService) {
        this.compactionService = compactionService;
    }

    /**
     * 工具参数绑定变量：调试页用本窗口的工具草稿，其它调用用已发布的配置。
     * 调试页没有凭证会话，起点等参数来自变量时按「智能体 + 账号 + 会话」生成 MCP 会话标识。
     */
    private void applyToolParamBindings(ChatRequest request, Agent agent,
                                        List<com.shimeta.model.PromptVariable> variables) {
        java.util.Map<String, java.util.Map<String, String>> bindings = request.getToolParamBindingsDraft() != null
                ? com.shimeta.tool.ToolParamTurn.sanitizeAll(request.getToolParamBindingsDraft())
                : com.shimeta.tool.ToolParamTurn.parse(agent.getToolsConfig());
        if (bindings.isEmpty()) {
            com.shimeta.tool.ToolParamTurn.clear();
            return;
        }
        java.util.Map<String, String> inputs;
        try {
            inputs = com.shimeta.model.PromptVariable.resolveInputs(variables, request.getInputs(), false);
        } catch (IllegalArgumentException e) {
            inputs = java.util.Map.of();
        }
        com.shimeta.tool.ToolParamTurn.begin(bindings, inputs);
        if (request.getNavigationBinding() == null) {
            String conversation = request.getConversationId();
            if (conversation == null || conversation.isBlank()) {
                if (request.getNewConversationId() == null) {
                    request.setNewConversationId(AgentConversationService.newConversationId());
                }
                conversation = request.getNewConversationId();
            }
            com.shimeta.mcp.NavigationTurn.consoleSession(OpenApiKeyService.sha256(
                    "console:" + agent.getId() + ":" + request.getAccount() + ":" + conversation.trim()));
        }
    }

    public ChatResponse chat(ChatRequest request, StreamSink sink) {
        long startTime = System.currentTimeMillis();
        RETRIEVED_FAQ_IMAGES.remove();
        RETRIEVED_FAQ_VIDEOS.remove();
        RETRIEVED_FIGURES.remove();
        RETRIEVED_ENTITIES.remove();

        boolean enableTrace = !Boolean.FALSE.equals(request.getTraceEnabled());
        ChatTraceContext existingTrace = ChatTraceContext.current();
        boolean ownTrace = enableTrace && existingTrace == null;
        ChatTraceContext traceCtx = enableTrace
                ? (ownTrace ? ChatTraceContext.begin(request.getAgentId(), null, null) : existingTrace)
                : null;

        String prepareStepId = traceCtx != null ? traceCtx.startStep("PREPARE", "权限与上下文准备", null, null) : null;
        // 运营看板：记下首段文字推送的时间
        long[] firstDelta = {0L};
        StreamSink timedSink = sink == null ? null : new StreamSink() {
            @Override
            public void onDelta(String text) {
                if (firstDelta[0] == 0L && text != null && !text.isEmpty()) {
                    firstDelta[0] = System.currentTimeMillis();
                }
                sink.onDelta(text);
            }

            @Override
            public boolean cancelled() {
                return sink.cancelled();
            }
        };
        try {
            try (var navigation = new com.shimeta.mcp.NavigationTurn(request.getNavigationBinding())) {
                ChatResponse result;
                try {
                    result = executeChat(request, timedSink, startTime, traceCtx, prepareStepId);
                } catch (RuntimeException e) {
                    recordOps(request, null, e, startTime, firstDelta[0]);
                    throw e;
                }
                result.setNavigation(navigation.card());
                try {
                    conversationService.saveReplyAttachments(result.getConversationId(), result.getImages(),
                            result.getVideos(), result.getNavigation(), result.getAttachments());
                } catch (RuntimeException e) {
                    log.warn("保存回答附件失败: {}", e.getMessage());
                }
                recordOps(request, result, null, startTime, firstDelta[0]);
                return result;
            }
        } finally {
            com.shimeta.tool.ToolParamTurn.clear();
            if (ownTrace) {
                ChatTraceContext.clear();
            }
        }
    }

    private KnowledgeOpsService knowledgeOpsService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setKnowledgeOpsService(KnowledgeOpsService knowledgeOpsService) {
        this.knowledgeOpsService = knowledgeOpsService;
    }

    /** 每轮写一条运营事件；评测不写，写失败不影响回答 */
    private void recordOps(ChatRequest request, ChatResponse response, RuntimeException error, long startTime, long firstDeltaAt) {
        if (knowledgeOpsService == null || request.isEvaluation()) {
            return;
        }
        knowledgeOpsService.record(request, response, error, startTime, firstDeltaAt);
    }

    private ChatResponse executeChat(ChatRequest request, StreamSink sink, long startTime,
                                     ChatTraceContext traceCtx, String prepareStepId) {
        Agent agent;
        List<String> knowledgeBaseIds;
        List<String> effectiveSkillIds;
        boolean effectiveAgenticKnowledge;
        String effectiveKnowledgeMode;
        List<com.shimeta.model.PromptVariable> effectivePromptVariables;
        try {
            agent = agentService.getById(request.getAgentId())
                    .orElseThrow(() -> new IllegalArgumentException("智能体不存在: " + request.getAgentId()));
            if (traceCtx != null) {
                traceCtx.setAgentMeta(agent.getId(), agent.getName());
            }

            com.shimeta.security.CurrentActor actor = com.shimeta.security.CurrentActor.get();
            if (actor != null && !resourceAuthorizationService.canRunAgent(actor, agent)) {
                throw new IllegalStateException("权限不足：无权运行或调用该智能体");
            }

            // 强校验智能体绑定的知识库依赖权限：
            // 智能体拥有者对所绑定的每一个知识库必须拥有有效的 USE 权限；
            // 若依赖失效或授权已撤销，在此立即阻断，严禁调用 LLM 或 Dify，且不产生任何数据库会话写入与外部调用！
            if (request.getKnowledgeBaseOverride() != null) {
                knowledgeBaseIds = request.getKnowledgeBaseOverride();
            } else if (request.getKnowledgeBaseIdsDraft() != null) {
                List<String> draftKbIds = normalizeIdList(request.getKnowledgeBaseIdsDraft());
                List<String> persistedKbIds = normalizeIdList(agent.getKnowledgeBaseIds());
                if (draftKbIds.equals(persistedKbIds)) {
                    resourceAuthorizationService.checkAgentKnowledgeBaseDependencies(agent);
                } else if (!draftKbIds.isEmpty() && actor != null) {
                    resourceAuthorizationService.checkRequestedKnowledgeBases(actor, draftKbIds);
                }
                knowledgeBaseIds = draftKbIds;
            } else {
                resourceAuthorizationService.checkAgentKnowledgeBaseDependencies(agent);
                knowledgeBaseIds = agent.getKnowledgeBaseIds();
            }
            request.setEffectiveKnowledgeBaseIds(knowledgeBaseIds);
            if (traceCtx != null) {
                traceCtx.setKnowledgeBases(knowledgeBaseIds, request.getKnowledgeBaseOverride() != null ? "override"
                        : request.getKnowledgeBaseIdsDraft() != null ? "draft" : "agent");
            }

            // 调试页技能草稿：仅在草稿与已发布列表不同时校验新增技能的可用权限
            if (request.getSkillIdsDraft() != null) {
                List<String> draftSkillIds = normalizeIdList(request.getSkillIdsDraft());
                List<String> persistedSkillIds = normalizeIdList(agent.getSkillIds());
                if (skillService != null && !draftSkillIds.equals(persistedSkillIds)) {
                    effectiveSkillIds = skillService.validateBindings(actor, draftSkillIds, persistedSkillIds);
                } else {
                    effectiveSkillIds = draftSkillIds;
                }
            } else {
                effectiveSkillIds = agent.getSkillIds();
            }

            effectiveKnowledgeMode = Agent.normalizeKnowledgeMode(
                    request.getKnowledgeModeDraft() != null && !request.getKnowledgeModeDraft().isBlank()
                            ? request.getKnowledgeModeDraft() : agent.getKnowledgeMode());
            // 深度检索的执行流程在后面的步骤接入；在那之前（以及开关关掉时）走先检索后回答
            effectiveAgenticKnowledge = Agent.KNOWLEDGE_AGENTIC.equals(effectiveKnowledgeMode);

            effectivePromptVariables = request.getPromptVariablesDraft() != null
                    ? com.shimeta.model.PromptVariable.normalizeList(request.getPromptVariablesDraft())
                    : agent.getPromptVariables();
        } catch (RuntimeException e) {
            if (traceCtx != null && prepareStepId != null) {
                traceCtx.failStep(prepareStepId, e.getMessage(), null);
            }
            throw e;
        }

        int effectiveMemoryTurns = request.getMemoryTurnsDraft() != null
                ? Math.max(0, Math.min(Agent.MAX_MEMORY_TURNS, request.getMemoryTurnsDraft()))
                : agent.resolveMemoryTurns();
        boolean effectiveMemoryCompression = effectiveMemoryTurns > 0
                && (request.getMemoryCompressionDraft() != null
                    ? Boolean.TRUE.equals(request.getMemoryCompressionDraft())
                    : Boolean.TRUE.equals(agent.getMemoryCompression()));

        // 上下文记忆：只带最近 N 轮问答（0 = 不带历史），无论调用方传了多少条
        request.setHistory(recentTurns(request.getHistory(), effectiveMemoryTurns, request.getMessage()));

        ChatResponse direct;
        if (useDeepRetrieval(effectiveKnowledgeMode, request, knowledgeBaseIds)) {
            direct = tryDeepRetrieval(agent, request, knowledgeBaseIds, sink, startTime, traceCtx, prepareStepId);
            if (direct != null) {
                return direct;
            }
        } else {
            // FAQ 优先直答：问题与 FAQ 匹配得足够准时直接返回标准答案，不调用模型
            direct = tryFaqDirectAnswer(agent, request, knowledgeBaseIds, sink, startTime, traceCtx, prepareStepId);
            if (direct != null) {
                return direct;
            }
            // 「有哪些 / 多少家」：按智能体的回答方式，可判定的由平台按结构化条目直接回答，不调用模型
            direct = tryEntityDirectAnswer(agent, request, knowledgeBaseIds, sink, startTime, traceCtx, prepareStepId);
            if (direct != null) {
                return direct;
            }
        }

        String userMessage = request.getMessage();
        String reply;
        String executionModel = agent.getModelName() != null && !agent.getModelName().isBlank()
                ? agent.getModelName()
                : "未指定";
        int promptTokens = 0;
        int cachedPromptTokens = 0;
        int completionTokens = 0;
        boolean realModelReply = false;
        String[] routedModel = { executionModel };
        String[] toolCalledHolder = { null };
        if (platformToolService != null) {
            toolRegistry.setPlatformConfigs(platformToolService.runtimeConfigs());
            toolRegistry.setDisabledPlatformTools(platformToolService.disabledToolCodes());
            toolRegistry.setHttpTools(platformToolService.httpRuntimeSpecs());
        }
        // 智能体勾选了 MCP 工具（函数名以 mcp_ 开头）才去查，其它对话不多这一次查询
        if (request.getEnabledTools() != null && request.getEnabledTools().stream().anyMatch(AiChatService::isMcpToolName)) {
            List<com.shimeta.mcp.McpToolSpec> specs = new java.util.ArrayList<>(
                    mcpServerService == null ? List.of() : mcpServerService.runtimeSpecs());
            // 工作流里调用的智能体不再带工作流工具，避免互相调用绕成圈
            if (workflowTools != null && !"workflow".equals(request.getChannel())) {
                specs.addAll(workflowTools.specs(agent.getOwnerId()));
                toolRegistry.setWorkflowInvoker(workflowTools::call);
            }
            toolRegistry.setMcpTools(specs);
        }
        applyToolParamBindings(request, agent, effectivePromptVariables);
        List<java.util.Map<String, Object>> tools = toolRegistry.getToolDefinitions(request.getEnabledTools());
        // 关联了技能：系统提示里列出技能目录，再加一个 load_skill 工具让模型按需读取完整步骤
        com.shimeta.skill.SkillSession skillSession = null;
        if (skillService != null && effectiveSkillIds != null && !effectiveSkillIds.isEmpty()) {
            List<com.shimeta.skill.SkillSpec> specs = skillService.runtimeSpecs(effectiveSkillIds);
            if (!specs.isEmpty()) {
                java.util.Set<String> available = new java.util.HashSet<>();
                for (java.util.Map<String, Object> tool : tools) {
                    if (tool.get("function") instanceof java.util.Map<?, ?> fn && fn.get("name") != null) {
                        available.add(String.valueOf(fn.get("name")));
                    }
                }
                skillSession = new com.shimeta.skill.SkillSession(specs, available, skillService::recordLoad);
                tools = new java.util.ArrayList<>(tools);
                tools.add(skillSession.toolDefinition());
                toolRegistry.setSkillSession(skillSession);
            }
        }
        // 模型自主检索：不在提问前检索，改为注册 search_knowledge 工具，由模型决定什么时候查、查什么。
        // 通道不支持工具调用时 invokeViaGateway 会退回先检索后回答
        KnowledgeSearchSession knowledgeSession = null;
        if (effectiveAgenticKnowledge && knowledgeBaseService != null
                && knowledgeBaseIds != null && !knowledgeBaseIds.isEmpty()) {
            java.util.Map<String, String> names = knowledgeBaseService.searchableNames(knowledgeBaseIds);
            if (!names.isEmpty()) {
                knowledgeSession = new KnowledgeSearchSession(names, knowledgeBaseService::buildRetrieval);
                tools = new java.util.ArrayList<>(tools);
                tools.add(knowledgeSession.toolDefinition());
                toolRegistry.setKnowledgeSession(knowledgeSession);
            }
        }
        toolRegistry.setCurrentContextAgentId(agent.getId());
        // 接入终端的联网搜索次数控制（只有开放接口带终端时才有）
        toolRegistry.setWebSearchQuota(request.getWebSearchQuota());
        // 启用了 DeepSeek 联网搜索时才取 Key（工具管理页单独填写的优先，否则用模型网关 DeepSeek 通道的）
        if (platformToolService != null && hasTool(tools, "deepseek_web_search")) {
            toolRegistry.setCurrentContextDeepSeekKey(platformToolService.resolveDeepSeekSearchKey());
        }

        // 当前请求 Key 优先，否则使用该智能体在数据库中加密保存的 Key。
        String bochaKey = firstNonBlank(
                extractBochaApiKey(request.getToolConfigs()),
                toolSecretService.getBochaApiKey(agent.getId())
        );
        if (bochaKey != null && !bochaKey.isBlank()) {
            toolRegistry.setCurrentContextBochaApiKey(bochaKey);
        }

        RouteTrace trace = new RouteTrace();
        trace.visionDraft = request.getVisionAnswerDraft();
        trace.visionLimitDraft = request.getVisionDailyLimitDraft();
        StringBuilder streamedText = new StringBuilder();
        StreamSink trackedSink = sink == null ? null : new StreamSink() {
            @Override
            public void onDelta(String text) {
                streamedText.append(text);
                sink.onDelta(text);
            }

            @Override
            public boolean cancelled() {
                return sink.cancelled();
            }
        };

        // 调试页带了本窗口的通道草稿就用草稿，否则用智能体已发布的选择
        boolean draftRoute = request.getRouteDraft() != null;
        com.shimeta.model.AgentRouteChoice routeChoice = draftRoute
                ? request.getRouteDraft() : com.shimeta.model.AgentRouteChoice.of(agent);

        // 解析并校验自定义提示词变量（必填且无默认值时直接返回明确提示，不浪费模型调用）
        java.util.Map<String, String> resolvedInputs = com.shimeta.model.PromptVariable.resolveInputs(
                effectivePromptVariables, request.getInputs(), true);

        // 仅当智能体开启了「记忆压缩」且续接已有会话时读取早期摘要（默认关闭，零额外查询）
        String memorySummary = (effectiveMemoryCompression
                && request.getConversationId() != null && !request.getConversationId().isBlank())
                ? conversationService.getMemorySummary(agent.getId(), request.getConversationId(), request.getAccount()).orElse(null)
                : null;

        if (traceCtx != null && prepareStepId != null) {
            int kbCount = knowledgeBaseIds != null ? knowledgeBaseIds.size() : 0;
            int skillCount = effectiveSkillIds != null ? effectiveSkillIds.size() : 0;
            int toolCount = tools != null ? tools.size() : 0;
            int historyCount = request.getHistory() != null ? request.getHistory().size() : 0;
            java.util.Map<String, Object> prepDetail = new java.util.LinkedHashMap<>();
            prepDetail.put("memoryTurnsConfig", effectiveMemoryTurns);
            prepDetail.put("memoryCompression", effectiveMemoryCompression);
            if (memorySummary != null) {
                prepDetail.put("memorySummaryChars", memorySummary.length());
            }
            prepDetail.put("historyMessages", historyCount);
            prepDetail.put("knowledgeBaseCount", kbCount);
            prepDetail.put("knowledgeMode", knowledgeModeLabel(effectiveKnowledgeMode));
            prepDetail.put("toolCount", toolCount);
            prepDetail.put("skillCount", skillCount);
            prepDetail.put("draftRoute", draftRoute);
            if (!resolvedInputs.isEmpty()) {
                prepDetail.put("promptVariables", resolvedInputs);
            }
            traceCtx.finishStep(prepareStepId,
                    String.format("历史 %d 条%s · 知识库 %d 个 · 工具 %d 个 · 技能 %d 个%s",
                            historyCount,
                            memorySummary != null ? "+记忆摘要" : "",
                            kbCount, toolCount, skillCount,
                            resolvedInputs.isEmpty() ? "" : " · 变量 " + resolvedInputs.size() + " 个"),
                    prepDetail);
        }

        try {
            OpenAiCompatibleClient.ChatResult routed = invokeViaGateway(agent, routeChoice, userMessage, request.getHistory(),
                    request.getGeneration(), request.getPrompt(), effectivePromptVariables, request.getInputs(), memorySummary, tools,
                    request.getEnabledTools(), knowledgeBaseIds, routedModel, trackedSink, trace);
            if (routed != null && routed.content() != null && !routed.content().isBlank()) {
                reply = routed.content();
                executionModel = routedModel[0];
                promptTokens = Math.max(0, routed.promptTokens());
                cachedPromptTokens = Math.max(0, routed.cachedPromptTokens());
                completionTokens = Math.max(0, routed.completionTokens());
                if (promptTokens + completionTokens == 0 && routed.totalTokens() > 0) {
                    completionTokens = routed.totalTokens();
                }
                // 流式中途断开时通道不会返回用量，这部分 Token 已经消耗，按文本长度估算
                if (promptTokens + completionTokens == 0 && trackedSink != null && trackedSink.cancelled()) {
                    promptTokens = trace.estimatedPromptTokens;
                    completionTokens = estimateTokens(reply);
                }
                realModelReply = true;
                if (routed.toolCalled() != null) {
                    toolCalledHolder[0] = routed.toolCalled();
                }
            } else if (trackedSink != null && trackedSink.cancelled()) {
                throw new StreamInterruptedException("调用方已断开连接", null);
            } else if (trace.routed) {
                throw new ChannelCallException(routed == null
                        ? channelFailureMessage(trace.lastError)
                        : "模型没有返回内容，请重试或换一种问法；如果持续出现，请到「模型网关」检查该通道");
            } else if (chatClient != null) {
                log.info("Invoking Spring AI ChatClient for Agent: [{}] with model: [{}]", agent.getName(), executionModel);
                
                String summaryBlock = (memorySummary != null && !memorySummary.isBlank())
                        ? "【早期对话记忆摘要】\n" + memorySummary.trim() : null;
                PromptLayout layout = buildPromptLayout(request.getPrompt(), agent, userMessage, request.getEnabledTools(),
                        null, summaryBlock, true, request.getInputs(), knowledgeBaseIds);
                var clientRequest = chatClient.prompt()
                        .system(layout.system());

                // 添加历史记录
                if (request.getHistory() != null && !request.getHistory().isEmpty()) {
                    for (ChatMessage msg : request.getHistory()) {
                        if ("user".equalsIgnoreCase(msg.getRole())) {
                            clientRequest = clientRequest.user(msg.getContent());
                        }
                    }
                }

                clientRequest = clientRequest.user(layout.user());
                var aiResponse = clientRequest.call().chatResponse();

                if (aiResponse != null && aiResponse.getResult() != null && aiResponse.getResult().getOutput() != null) {
                    reply = aiResponse.getResult().getOutput().getText();
                    realModelReply = true;
                    if (aiResponse.getMetadata() != null && aiResponse.getMetadata().getUsage() != null) {
                        var usage = aiResponse.getMetadata().getUsage();
                        promptTokens = usage.getPromptTokens() == null ? 0 : usage.getPromptTokens();
                        completionTokens = usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens();
                    }
                } else {
                    throw new ChannelCallException("模型没有返回内容，请重试或换一种问法；如果持续出现，请到「模型网关」检查该通道");
                }
            } else {
                throw new ChannelCallException(NO_CHANNEL_MESSAGE);
            }
        } catch (StreamInterruptedException ex) {
            // 输出到一半中断：拿不到用量，按文本长度估算后计入，算一次失败调用
            if (!request.isEvaluation()) agentService.recordInvocation(agent.getId(), System.currentTimeMillis() - startTime,
                    trace.estimatedPromptTokens, estimateTokens(streamedText.toString()), false, trace.failoverFrom != null, 0);
            throw ex;
        } catch (Exception ex) {
            log.warn("模型调用失败: {}", ex.getMessage());
            // 下面直接抛错，走不到末尾的统计，这里先记一次失败调用
            if (!request.isEvaluation()) agentService.recordInvocation(agent.getId(), System.currentTimeMillis() - startTime,
                    0, 0, false, trace.failoverFrom != null, 0);
            throw modelFailure(ex);
        } finally {
            toolRegistry.clearCurrentContext();
        }
        List<String> skillsLoaded = skillSession != null ? skillSession.loadedNames() : List.of();
        List<String> knowledgeSearches = knowledgeSession != null ? knowledgeSession.queries() : List.of();
        List<String> faqImages = RETRIEVED_FAQ_IMAGES.get();
        List<String> faqVideos = RETRIEVED_FAQ_VIDEOS.get();
        if ((faqImages == null || faqImages.isEmpty()) && (faqVideos == null || faqVideos.isEmpty()) && knowledgeSession != null) {
            faqImages = knowledgeSession.faqImages();
            faqVideos = knowledgeSession.faqVideos();
        }
        List<com.shimeta.model.ChatAttachment> figures = RETRIEVED_FIGURES.get();
        if ((figures == null || figures.isEmpty()) && knowledgeSession != null) {
            figures = knowledgeSession.figures();
        }
        RETRIEVED_FAQ_IMAGES.remove();
        RETRIEVED_FAQ_VIDEOS.remove();
        RETRIEVED_FIGURES.remove();

        reply = cleanAnswer(reply);
        checkAgainstEntities(reply, RETRIEVED_ENTITIES.get());
        RETRIEVED_ENTITIES.remove();

        long latencyMs = System.currentTimeMillis() - startTime;
        int tokens = promptTokens + completionTokens;
        if (!request.isEvaluation()) agentService.recordInvocation(agent.getId(), latencyMs, promptTokens, completionTokens, realModelReply,
                trace.failoverFrom != null, cachedPromptTokens);
        // 备用通道只是临时顶替，不能把智能体自己的模型设置改成备用模型；
        // 调试草稿和智能体自选的通道都由用户明确指定了模型，不能被这里改写
        if (realModelReply && trace.failoverFrom == null && !draftRoute && !routeChoice.isCustom() && !request.isEvaluation()) {
            agentService.recordExecutedModel(agent.getId(), executionModel);
        }

        ChatResponse response = new ChatResponse(
                agent.getId(),
                agent.getName(),
                reply,
                latencyMs,
                executionModel,
                tokens
        );
        response.setToolCalled(toolCalledHolder[0]);
        response.setImages(faqImages);
        response.setVideos(faqVideos);
        response.setAttachments(figures);
        response.setSkillsLoaded(skillsLoaded);
        response.setKnowledgeSearches(knowledgeSearches);
        response.setPromptTokens(promptTokens);
        response.setCachedPromptTokens(cachedPromptTokens);
        response.setCompletionTokens(completionTokens);
        response.setFailoverFrom(realModelReply ? trace.failoverFrom : null);
        response.setChannel(trace.channel);
        response.setRouteNotice(trace.routeNotice);
        response.setDegraded(!realModelReply);
        response.setSource("MODEL");
        if (traceCtx != null) {
            ChatTrace chatTrace = traceCtx.snapshotOk(
                    executionModel,
                    trace.channel,
                    realModelReply ? trace.failoverFrom : null,
                    trace.routeNotice,
                    promptTokens,
                    cachedPromptTokens,
                    completionTokens
            );
            response.setTrace(chatTrace);
            traceCtx.setSerializedTrace(serializeTrace(chatTrace));
        }
        if (request.isEvaluation()) {
            return response;
        }
        AgentConversation conversation = conversationService.appendTurn(
                agent.getId(),
                request.getConversationId(),
                request.getAccount(),
                userMessage,
                reply,
                executionModel,
                latencyMs,
                tokens,
                request.getNewConversationId()
        );
        response.setConversationId(conversation.getId());
        if (realModelReply && compactionService != null && effectiveMemoryCompression) {
            compactionService.compactAgentAsync(agent, conversation.getId());
        }
        return response;
    }

    /** FAQ 直答的模型名：用量统计、会话记录和返回的 model 都用它，区别于真实模型 */
    public static final String FAQ_DIRECT_MODEL = "faq-direct";

    private FaqDirectAnswerService faqDirectAnswerService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFaqDirectAnswerService(FaqDirectAnswerService faqDirectAnswerService) {
        this.faqDirectAnswerService = faqDirectAnswerService;
    }

    /** 平台按结构化条目直接回答的模型名 */
    public static final String ENTITY_DIRECT_MODEL = "entity-direct";

    private com.shimeta.service.entity.KnowledgeEntityService entityService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEntityService(@org.springframework.context.annotation.Lazy com.shimeta.service.entity.KnowledgeEntityService entityService) {
        this.entityService = entityService;
    }

    /**
     * 回答方式：DIRECT 只要筛出了条目就由平台回答；AUTO 问数量、问精确名单时平台回答，问推荐、比较或只在介绍里找到时交给模型；
     * MODEL（默认，老智能体）一律交给模型（名单放进提示词）。传了提示词覆盖时也交给模型。
     */
    static boolean shouldAnswerDirectly(String mode, com.shimeta.service.entity.EntityQuery.Result r, String query) {
        if (r == null || r.all().isEmpty()) {
            return false;
        }
        if (Agent.ENTITY_DIRECT.equals(mode)) {
            return true;
        }
        if (!Agent.ENTITY_AUTO.equals(mode)) {
            return false;
        }
        if (com.shimeta.service.entity.EntityQuery.looksLikeRecommendation(query)) {
            return false;
        }
        return r.intent() == com.shimeta.service.entity.EntityQuery.Intent.COUNT || !r.secondary();
    }

    private ChatResponse tryEntityDirectAnswer(Agent agent, ChatRequest request, List<String> knowledgeBaseIds,
                                               StreamSink sink, long startTime, ChatTraceContext traceCtx, String prepareStepId) {
        String mode = Agent.normalizeEntityAnswerMode(request.getEntityAnswerModeDraft() != null
                ? request.getEntityAnswerModeDraft() : agent.getEntityAnswerMode());
        if (entityService == null || Agent.ENTITY_MODEL.equals(mode) || knowledgeBaseIds == null || knowledgeBaseIds.isEmpty()
                || request.getMessage() == null || request.getMessage().isBlank() || request.isPromptOverridden()) {
            return null;
        }
        com.shimeta.service.entity.KnowledgeEntityService.Answer answer;
        try {
            answer = entityService.answer(knowledgeBaseIds, request.getMessage());
        } catch (RuntimeException e) {
            log.warn("结构化名单出错，改走正常流程: {}", e.getMessage());
            return null;
        }
        var r = answer == null ? null : answer.result();
        if (!shouldAnswerDirectly(mode, r, request.getMessage())) {
            return null;
        }
        return commitEntityDirect(agent, request, r, mode, sink, startTime, traceCtx, prepareStepId);
    }

    private ChatResponse commitEntityDirect(Agent agent, ChatRequest request, com.shimeta.service.entity.EntityQuery.Result r,
                                            String mode, StreamSink sink, long startTime, ChatTraceContext traceCtx,
                                            String prepareStepId) {
        var d = com.shimeta.service.entity.EntityQuery.direct(r);
        if (traceCtx != null) {
            java.util.Map<String, Object> detail = new java.util.LinkedHashMap<>(
                    com.shimeta.service.entity.KnowledgeEntityService.describe(r));
            detail.put("mode", mode);
            detail.put("page", d.page() + " / " + d.pages());
            detail.put("shown", d.shownNames().size());
            detail.put("modelCalls", 0);
            traceCtx.recordInstantStep("ENTITY_DIRECT", "平台直接回答", "ok",
                    String.format("可以确认 %d 家 · 还不能确认 %d 家 · 不调用模型", r.confirmed().size(), r.possible().size()), detail);
            if (prepareStepId != null) {
                traceCtx.finishStep(prepareStepId, "按结构化条目直接回答，不调用模型", java.util.Map.of());
            }
        }
        ChatResponse response = directResponse(agent, request, d.text(), List.of(), List.of(), ENTITY_DIRECT_MODEL, sink,
                startTime, traceCtx);
        response.setSource("ENTITY");
        return response;
    }

    private com.shimeta.rag.deep.DeepRetrievalService deepRetrievalService;

    @Autowired(required = false)
    public void setDeepRetrievalService(@org.springframework.context.annotation.Lazy com.shimeta.rag.deep.DeepRetrievalService deepRetrievalService) {
        this.deepRetrievalService = deepRetrievalService;
    }

    private boolean useDeepRetrieval(String mode, ChatRequest request, List<String> knowledgeBaseIds) {
        return Agent.KNOWLEDGE_VERIFIED.equals(mode) && deepRetrievalService != null
                && featureGate != null && featureGate.enabled(com.shimeta.feature.FeatureGate.DEEP_RETRIEVAL)
                && knowledgeBaseIds != null && !knowledgeBaseIds.isEmpty()
                && request.getMessage() != null && !request.getMessage().isBlank() && !request.isPromptOverridden();
    }

    /** 深度检索。直接回答或按核对过的证据回答并提交；返回 null 表示走后面的普通流程（闲聊、来源故障、分析出错） */
    private ChatResponse tryDeepRetrieval(Agent agent, ChatRequest request, List<String> knowledgeBaseIds, StreamSink sink,
                                          long startTime, ChatTraceContext traceCtx, String prepareStepId) {
        com.shimeta.rag.deep.DeepRetrievalService.Result result;
        com.shimeta.rag.deep.RunContext ctx;
        com.shimeta.rag.deep.VerifiedPolicy activePolicy;
        // 规划和回答两次调用的 token：输入、输出
        int[] usage = new int[2];
        com.shimeta.model.FaqDirectSettings.Effective faq =
                com.shimeta.model.FaqDirectSettings.resolve(agent, request.getFaqDirectDraft());
        try {
            var policy = request.getVerifiedPolicyDraft() != null ? request.getVerifiedPolicyDraft()
                    : agent.getVerifiedPolicy() != null ? agent.getVerifiedPolicy()
                    : com.shimeta.rag.deep.VerifiedPolicy.defaults();
            policy = policy.normalized();
            activePolicy = policy;
            var provider = gatewayService.chatProvider(agent.getPrimaryProviderId(), agent.getModelName()).orElse(null);
            var choice = policy.profile().resolve(provider == null ? null : provider.getCapabilityProbe(), false,
                    provider == null ? null : provider.getContextWindow());
            ctx = new com.shimeta.rag.deep.RunContext(com.shimeta.security.CurrentActor.get(), knowledgeBaseIds,
                    choice.limits().cappedBy(policy.limits()), () -> sink != null && sink.cancelled());
            result = deepRetrievalService.route(ctx, request.getMessage(), faq.threshold(),
                    (system, user, timeoutMs) -> askDeepModel(agent, request, system, user, timeoutMs, 512, usage));
        } catch (RuntimeException e) {
            log.warn("深度检索分析出错，按普通流程回答: {}", e.getMessage());
            return null;
        }
        if (traceCtx != null) {
            java.util.Map<String, Object> detail = new java.util.LinkedHashMap<>();
            detail.put("shape", result.analysis().shape().name());
            detail.put("conditions", result.analysis().conditions());
            detail.put("route", result.route().name());
            if (result.plan() != null) {
                detail.put("subQuestions", result.plan().subQuestions());
            }
            if (!result.notes().isEmpty()) {
                detail.put("notes", result.notes());
            }
            String summary = switch (result.route()) {
                case CHITCHAT -> "问候闲聊，按普通方式回复";
                case FAQ_DIRECT -> "FAQ 完整命中，直接回答";
                case ENTITY_DIRECT -> "名单完整，直接回答";
                default -> "需要查资料";
            };
            traceCtx.recordInstantStep("DEEP_ANALYZE", "深度检索 · 问题分析", "ok",
                    result.notes().isEmpty() ? summary : summary + " · " + String.join("；", result.notes()), detail);
        }
        if (result.faq() != null) {
            var decision = new com.shimeta.model.FaqDecision();
            request.setFaqDecision(decision);
            decision.setTopScore(result.faq().similarity());
            decision.setTopQuestion(result.faq().faq().getQuestion());
            decision.setFaqId(result.faq().faq().getId());
            decision.setKnowledgeBaseId(result.faq().faq().getKnowledgeBaseId());
            decision.setMethod(result.faq().method());
            return commitFaqDirect(agent, request, result.faq(), decision, new java.util.LinkedHashMap<>(), null, sink,
                    startTime, traceCtx, prepareStepId);
        }
        if (result.entity() != null) {
            return commitEntityDirect(agent, request, result.entity(), Agent.ENTITY_AUTO, sink, startTime, traceCtx,
                    prepareStepId);
        }
        // 无条件的名单题走普通流程：那里有平台按全部条目整理的名单，比按页取证据全
        if (result.route() == com.shimeta.rag.deep.DeepRetrievalService.Route.CHITCHAT
                || result.route() == com.shimeta.rag.deep.DeepRetrievalService.Route.CATALOG || knowledgeBaseService == null) {
            return null;
        }
        DeepFindings found = collectDeepEvidence(ctx, request.getMessage(), result, traceCtx);
        if (found == null) {
            return null;
        }
        return answerFromEvidence(agent, request, ctx, result, found, activePolicy, usage, sink, startTime, traceCtx,
                prepareStepId);
    }

    /** 证据带的附件：FAQ 的图片视频按地址，文档的图按 ID 签名；都去重 */
    private com.shimeta.workflow.WorkflowExecutor.Retrieved mediaOf(List<com.shimeta.rag.deep.Evidence> used) {
        List<String> images = new java.util.ArrayList<>();
        List<String> videos = new java.util.ArrayList<>();
        java.util.LinkedHashSet<String> figureIds = new java.util.LinkedHashSet<>();
        for (var evidence : used) {
            for (String media : evidence.mediaIds()) {
                if (com.shimeta.rag.deep.SourceRef.FAQ.equals(evidence.source().kind())) {
                    List<String> target = "video".equalsIgnoreCase(KnowledgeBaseService.faqMediaKind(media)) ? videos : images;
                    if (!target.contains(media)) {
                        target.add(media);
                    }
                } else {
                    figureIds.add(media);
                }
            }
        }
        return new com.shimeta.workflow.WorkflowExecutor.Retrieved(null, images, videos,
                knowledgeBaseService.evidenceFigures(List.copyOf(figureIds)));
    }

    /** 工作流的深度检索节点：取证据和事实，不调回答模型 */
    com.shimeta.workflow.WorkflowExecutor.DeepResult deepForWorkflow(Agent agent, ChatRequest request, List<String> kbIds,
            String profileName, String question, long remainingMs, com.shimeta.security.CurrentActor actor, StreamSink sink) {
        if (featureGate == null || !featureGate.enabled(com.shimeta.feature.FeatureGate.DEEP_RETRIEVAL)) {
            return com.shimeta.workflow.WorkflowExecutor.DeepResult.error("深度检索是专业版功能，还没有开通");
        }
        if (deepRetrievalService == null || knowledgeBaseService == null || remainingMs <= 0) {
            return com.shimeta.workflow.WorkflowExecutor.DeepResult.error("深度检索现在不可用或流程时间已用完");
        }
        var profile = profileName == null || profileName.isBlank()
                ? com.shimeta.rag.deep.Profile.AUTO : com.shimeta.rag.deep.Profile.valueOf(profileName);
        var provider = gatewayService.chatProvider(agent.getPrimaryProviderId(), agent.getModelName()).orElse(null);
        var chosen = profile.resolve(provider == null ? null : provider.getCapabilityProbe(), false,
                provider == null ? null : provider.getContextWindow()).limits();
        var limits = new com.shimeta.rag.deep.Limits(chosen.retrievals(), chosen.pages(), chosen.dataRequests(),
                chosen.modelRequests(), Math.min(chosen.timeoutMs(), remainingMs), chosen.maxRecords());
        var ctx = new com.shimeta.rag.deep.RunContext(actor, kbIds, limits, () -> sink != null && sink.cancelled());
        int[] usage = new int[2];
        var result = deepRetrievalService.route(ctx, question,
                com.shimeta.model.FaqDirectSettings.resolve(agent, null).threshold(),
                (system, user, timeoutMs) -> askDeepModel(agent, request, system, user, timeoutMs, 512, usage));
        if (result.faq() != null) {
            var m = result.faq();
            return new com.shimeta.workflow.WorkflowExecutor.DeepResult("complete", "FAQ 完整命中",
                    m.faq().getAnswer().strip(), List.of(), List.of(), "COMPLETE", "SATISFIED", null,
                    new com.shimeta.workflow.WorkflowExecutor.Retrieved(null, m.images(), m.videos()), 0, 0);
        }
        if (result.entity() != null) {
            var direct = com.shimeta.service.entity.EntityQuery.direct(result.entity());
            return new com.shimeta.workflow.WorkflowExecutor.DeepResult("complete", "名单完整",
                    direct.text(), List.of(), List.of(), "COMPLETE", "SATISFIED", true, null, 0, 0);
        }
        DeepFindings found = collectDeepEvidence(ctx, question, result, ChatTraceContext.current());
        if (found == null) {
            return com.shimeta.workflow.WorkflowExecutor.DeepResult.error("查资料出错");
        }
        var node = com.shimeta.rag.deep.NodeResult.of(result, found.outcome(), found.review());
        if ("error".equals(node.port())) {
            return com.shimeta.workflow.WorkflowExecutor.DeepResult.error("知识库检索失败：" + node.stopReason());
        }
        return new com.shimeta.workflow.WorkflowExecutor.DeepResult(node.port(),
                "证据 " + found.outcome().evidence().size() + " 条 · " + node.stopReason(), node.text(), node.facts(),
                node.missing(), node.coverage(), node.stopReason(),
                result.route() == com.shimeta.rag.deep.DeepRetrievalService.Route.CATALOG
                        ? found.outcome().listComplete() : null,
                mediaOf(node.used()), usage[0], usage[1]);
    }

    private record DeepFindings(com.shimeta.rag.deep.RetrievalLoop.Outcome outcome,
                                com.shimeta.rag.deep.EvidenceVerifier.Review review) {
    }

    /** 生成回答并提交：推送、计量一次、写入会话。附件只带用到的证据的 */
    private ChatResponse answerFromEvidence(Agent agent, ChatRequest request, com.shimeta.rag.deep.RunContext ctx,
                                            com.shimeta.rag.deep.DeepRetrievalService.Result result, DeepFindings found,
                                            com.shimeta.rag.deep.VerifiedPolicy policy, int[] usage, StreamSink sink,
                                            long startTime, ChatTraceContext traceCtx, String prepareStepId) {
        List<String> known = List.of();
        String list = "";
        if (entityService != null) {
            var all = entityService.answer(ctx.knowledgeBaseIds(), request.getMessage());
            known = all == null ? List.of() : all.knownNames();
            if (result.analysis().shape() == com.shimeta.rag.deep.QueryShape.ENUM && all != null && all.result() != null) {
                list = "\n" + com.shimeta.service.entity.EntityQuery.block(all.result());
            }
        }
        String platformList = list;
        String style = personaStyle(agent, request);
        com.shimeta.rag.deep.AnswerComposer.Answer answer;
        try {
            answer = com.shimeta.rag.deep.AnswerComposer.compose(request.getMessage(), result, found.outcome(),
                    found.review(), policy, known, (system, user) -> {
                        if (ctx.halted() != null || !ctx.budget().tryAcquire(com.shimeta.rag.deep.Budget.Kind.MODEL, 1)) {
                            throw new IllegalStateException("时间或模型次数用完");
                        }
                        return askDeepModel(agent, request, system + style, user + platformList, ctx.limits().timeoutMs(), 1024, usage);
                    });
        } catch (RuntimeException e) {
            if (!request.isEvaluation()) {
                agentService.recordInvocation(agent.getId(), System.currentTimeMillis() - startTime, usage[0], usage[1],
                        false, false, 0);
            }
            throw modelFailure(e);
        }
        if (answer == null) {
            return null;
        }
        var media = mediaOf(answer.used());
        List<String> images = media.images();
        List<String> videos = media.videos();
        List<com.shimeta.model.ChatAttachment> figures = media.figures();
        if (traceCtx != null) {
            traceCtx.recordInstantStep("DEEP_ANSWER", "深度检索 · 生成回答", "ok",
                    answer.note() + " · 用到 " + answer.used().size() + " 条证据", java.util.Map.of(
                            "evidenceIds", answer.used().stream().map(com.shimeta.rag.deep.Evidence::id).toList(),
                            "modelRequests", ctx.budget().used(com.shimeta.rag.deep.Budget.Kind.MODEL),
                            "retrievals", ctx.budget().used(com.shimeta.rag.deep.Budget.Kind.RETRIEVAL),
                            "promptTokens", usage[0], "completionTokens", usage[1]));
            if (prepareStepId != null) {
                traceCtx.finishStep(prepareStepId, "按深度检索的证据回答", java.util.Map.of());
            }
        }
        String reply = answer.text();
        if (sink != null && !sink.cancelled()) {
            sink.onDelta(reply);
        }
        long latencyMs = System.currentTimeMillis() - startTime;
        int tokens = usage[0] + usage[1];
        if (!request.isEvaluation()) {
            agentService.recordInvocation(agent.getId(), latencyMs, usage[0], usage[1], true, false, 0);
        }
        // 记实际用的模型：调试页草稿通道和智能体已发布的可能不同
        String model = answer.modelUsed() || tokens > 0 ? deepModel(agent, request).model() : "深度检索模板";
        ChatResponse response = new ChatResponse(agent.getId(), agent.getName(), reply, latencyMs, model, tokens);
        response.setImages(images);
        response.setVideos(videos);
        response.setAttachments(figures);
        response.setPromptTokens(usage[0]);
        response.setCachedPromptTokens(0);
        response.setCompletionTokens(usage[1]);
        response.setDegraded(false);
        response.setSource("DEEP");
        if (traceCtx != null) {
            ChatTrace chatTrace = traceCtx.snapshotOk(model, null, null, null, usage[0], 0, usage[1]);
            response.setTrace(chatTrace);
            traceCtx.setSerializedTrace(serializeTrace(chatTrace));
        }
        if (request.isEvaluation()) {
            return response;
        }
        AgentConversation conversation = conversationService.appendTurn(agent.getId(), request.getConversationId(),
                request.getAccount(), request.getMessage(), reply, model, latencyMs, tokens,
                request.getNewConversationId());
        response.setConversationId(conversation.getId());
        return response;
    }

    /** 补查循环。每一轮记一个调用链路步骤；出错只记日志，不影响回答 */
    private DeepFindings collectDeepEvidence(com.shimeta.rag.deep.RunContext ctx, String question,
                                     com.shimeta.rag.deep.DeepRetrievalService.Result result, ChatTraceContext traceCtx) {
        try {
            List<com.shimeta.service.entity.EntityQuery.Candidate> named = new java.util.ArrayList<>();
            if (entityService != null) {
                ctx.knowledgeBaseIds().forEach(kbId -> named.addAll(entityService.named(kbId, question)));
            }
            var verifier = new com.shimeta.rag.deep.EvidenceVerifier(question, named, result.analysis().conditions(),
                    e -> knowledgeBaseService.sourceAuthority(e.source()));
            var outcome = deepRetrievalService.collect(ctx, question, result,
                    (query, extra) -> knowledgeBaseService.collectEvidence(ctx.knowledgeBaseIds(), query,
                            com.shimeta.rag.pipeline.ContextBudgetPruner.DEFAULT_MAX_CONTEXT_TOKENS, extra),
                    round -> {
                        if (traceCtx == null) {
                            return;
                        }
                        java.util.Map<String, Object> detail = new java.util.LinkedHashMap<>();
                        detail.put("subQuestion", round.subId());
                        detail.put("query", ChatTraceContext.truncate(round.query(), 200));
                        detail.put("hits", round.hits());
                        detail.put("added", round.added());
                        detail.put("newEvidence", round.fresh().stream().limit(8).map(e -> java.util.Map.of(
                                "id", e.id(), "kbId", e.source().kbId(),
                                "source", e.source().locator() == null ? e.source().kind() : e.source().locator(),
                                "snippet", ChatTraceContext.truncate(e.text(), 200))).toList());
                        detail.put("elapsedMs", round.elapsedMs());
                        detail.put("retrievalsLeft", round.retrievalsLeft());
                        detail.put("pagesLeft", round.pagesLeft());
                        detail.put("requestsLeft", round.requestsLeft());
                        traceCtx.recordInstantStep("DEEP_ROUND", "深度检索 · 查资料", "ok",
                                String.format("命中 %d 条 · 新增 %d 条%s", round.hits(), round.added(),
                                        round.stop() == null ? "" : " · 停止：" + round.stop()), detail);
                    }, verifier::accept);
            var review = verifier.review(com.shimeta.rag.deep.DeepRetrievalService.subQuestions(question, result),
                    outcome.evidence());
            if (traceCtx != null) {
                java.util.Map<String, Object> detail = new java.util.LinkedHashMap<>();
                var stop = review.conflicts().isEmpty() ? outcome.stop() : com.shimeta.rag.deep.StopReason.CONFLICT;
                detail.put("stopReason", stop.name());
                detail.put("facts", review.facts().stream().limit(20).toList());
                detail.put("conflicts", review.conflicts());
                detail.put("dropped", verifier.dropped().stream().limit(20).toList());
                detail.put("evidence", outcome.evidence().size());
                detail.put("listComplete", outcome.listComplete());
                var missing = new java.util.ArrayList<>(outcome.missing());
                missing.addAll(review.missing());
                detail.put("missing", missing);
                traceCtx.recordInstantStep("DEEP_RESULT", "深度检索 · 查完", "ok",
                        String.format("证据 %d 条 · 丢弃 %d 条 · 缺 %d 项 · 冲突 %d 项 · %s", outcome.evidence().size(),
                                verifier.dropped().size(), missing.size(), review.conflicts().size(), stop), detail);
            }
            return new DeepFindings(outcome, review);
        } catch (RuntimeException e) {
            log.warn("深度检索取证据出错: {}", e.getMessage());
            return null;
        }
    }

    /** 智能体的系统提示词只用来定语气和排版：深度检索的事实只能来自核对过的资料 */
    private String personaStyle(Agent agent, ChatRequest request) {
        String persona = firstNonBlank(request.getPrompt(), agent.getSystemPrompt());
        if (persona == null || persona.isBlank()) {
            return "";
        }
        var variables = request.getPromptVariablesDraft() != null
                ? com.shimeta.model.PromptVariable.normalizeList(request.getPromptVariablesDraft())
                : agent.getPromptVariables();
        String rendered = buildPromptLayout(persona, agent, request.getMessage(), List.of(), null, null, false,
                request.getInputs(), List.of(), variables).system();
        return "\n\n下面是这个智能体的人设，只按它决定称呼、语气、长短和排版。"
                + "里面写的具体事实不能当作回答依据，和上面的要求冲突时以上面为准。\n<人设>\n" + rendered + "\n</人设>";
    }

    private record DeepModel(com.shimeta.model.LlmProvider provider, String model) {
    }

    /** 深度检索规划和回答用的通道与模型：调试页草稿优先 */
    private DeepModel deepModel(Agent agent, ChatRequest request) {
        com.shimeta.model.AgentRouteChoice choice = request.getRouteDraft() != null
                ? request.getRouteDraft() : com.shimeta.model.AgentRouteChoice.of(agent);
        var route = resolveAgentRoute(choice).orElseThrow(() -> new IllegalStateException(NO_CHANNEL_MESSAGE)).route();
        String model = choice.getModelName() != null && !choice.getModelName().isBlank()
                ? choice.getModelName() : route.primary().getDefaultModel();
        return new DeepModel(route.primary(), model);
    }

    private String askDeepModel(Agent agent, ChatRequest request, String system, String user, long timeoutMs,
                                int maxTokens, int[] usage) {
        DeepModel target = deepModel(agent, request);
        ChatGeneration generation = new ChatGeneration();
        generation.setTemperature(0.0);
        generation.setMaxTokens(maxTokens);
        var completion = gatewayService.completeOnce(new LlmGatewayService.BackgroundRoute(target.provider(), target.model()),
                List.of(java.util.Map.of("role", "system", "content", system),
                        java.util.Map.of("role", "user", "content", user)),
                generation, (int) timeoutMs);
        usage[0] += Math.max(0, completion.promptTokens());
        usage[1] += Math.max(0, completion.completionTokens());
        return completion.content();
    }

    /** 工作流的大模型节点：用智能体的模型通道生成，不带工具、不自动检索；资料放不下时截短 */
    com.shimeta.workflow.WorkflowExecutor.Generation generateForWorkflow(Agent agent, ChatRequest request,
            com.shimeta.workflow.WorkflowExecutor.LlmCall call, StreamSink sink) {
        com.shimeta.model.AgentRouteChoice choice = call.providerId() != null
                ? new com.shimeta.model.AgentRouteChoice(call.providerId(), null, call.model())
                : request.getRouteDraft() != null ? request.getRouteDraft() : com.shimeta.model.AgentRouteChoice.of(agent);
        LlmGatewayService.AgentRoute agentRoute = resolveAgentRoute(choice)
                .orElseThrow(() -> new IllegalStateException(NO_CHANNEL_MESSAGE));
        LlmGatewayService.ResolvedRoute route = agentRoute.route();
        com.shimeta.model.LlmProvider fallback = route.fallback() != null && gatewayService.hasKey(route.fallback())
                ? route.fallback() : null;
        String base = call.inheritAgentPrompt()
                ? joinNonBlank(firstNonBlank(request.getPrompt(), agent.getSystemPrompt()), call.prompt())
                : call.prompt();
        if (base == null || base.isBlank()) {
            base = "你是一个通用智能助手。";
        }
        boolean hasEvidence = call.evidence() != null && !call.evidence().isBlank();
        if (hasEvidence) {
            base += "\n\n只根据用户消息里的资料回答；资料里没有的内容要说不知道，不要编造。";
        }
        PromptLayout layout = buildPromptLayout(base, agent, call.message(), List.of(), null, null, false,
                request.getInputs(), List.of(), agent.getPromptVariables());
        ChatGeneration generation = withAgentDefaults(request.getGeneration(), agent).copy();
        List<ChatMessage> history = call.useHistory() && request.getHistory() != null ? request.getHistory() : List.of();
        String evidence = hasEvidence ? call.evidence() : null;
        ContextWindowPlanner.Plan plan = ContextWindowPlanner.plan(smallerWindow(route.primary(), fallback), generation.getMaxTokens());
        if (plan != null) {
            int room = plan.inputBudget() - ContextWindowPlanner.messageTokens(layout.system())
                    - ContextWindowPlanner.messageTokens(layout.user());
            if (evidence != null) {
                evidence = truncateTokens(evidence, Math.max(0, room));
                room -= estimateTokens(evidence);
            }
            history = ContextWindowPlanner.fitHistory(history, Math.max(0, room));
            generation.setMaxTokens(plan.outputTokens());
        }
        String user = evidence == null || evidence.isBlank() ? layout.user()
                : buildUserContent(layout.user().substring(0, layout.user().indexOf("\n\n")), evidence, call.message());
        var messages = OpenAiCompatibleClient.toMessages(layout.system(), user, history);
        StreamSink stream = call.stream() == null ? null : new StreamSink() {
            @Override
            public void onDelta(String text) {
                call.stream().accept(text);
            }

            @Override
            public boolean cancelled() {
                return sink != null && sink.cancelled();
            }
        };
        String[] model = {null};
        OpenAiCompatibleClient.ChatResult result = callProvider(route.primary(), route.primaryKey(), agentRoute.model(),
                generation, route.timeoutMs(), route.maxRetries(), messages, List.of(), model, stream);
        if (result == null && fallback != null) {
            result = callProvider(fallback, route.fallbackKey(), agentRoute.model(), generation, route.timeoutMs(),
                    route.maxRetries(), messages, List.of(), model, stream);
        }
        if (result == null) {
            throw new IllegalStateException("模型通道调用失败");
        }
        int prompt = Math.max(0, result.promptTokens());
        int completion = Math.max(0, result.completionTokens());
        if (prompt + completion == 0) {
            completion = result.totalTokens() > 0 ? result.totalTokens() : estimateTokens(result.content());
        }
        return new com.shimeta.workflow.WorkflowExecutor.Generation(result.content(), prompt, completion, model[0]);
    }

    /**
     * 工作流里指定调用一个工具：和模型调用工具走同一套启用检查、参数绑定和权限，不经过模型。
     * 只能调用这个智能体启用了的工具。参数按工具声明的类型转换。
     */
    String callWorkflowTool(Agent agent, ChatRequest request, String function, java.util.Map<String, Object> arguments) {
        // 工具就是节点选的那一个
        List<String> enabled = List.of(function);
        try {
            if (platformToolService != null) {
                toolRegistry.setPlatformConfigs(platformToolService.runtimeConfigs());
                toolRegistry.setDisabledPlatformTools(platformToolService.disabledToolCodes());
                toolRegistry.setHttpTools(platformToolService.httpRuntimeSpecs());
            }
            if (mcpServerService != null && isMcpToolName(function)) {
                toolRegistry.setMcpTools(mcpServerService.runtimeSpecs());
            }
            applyToolParamBindings(request, agent, agent.getPromptVariables());
            if (arguments.get("device_id") instanceof String device && !device.isBlank()) {
                // 走和智能体参数绑定相同的通道，导航工具才认这个设备号并保持会话
                com.shimeta.tool.ToolParamTurn.begin(java.util.Map.of(function, java.util.Map.of("device_id", "device")),
                        java.util.Map.of("device", device));
                com.shimeta.mcp.NavigationTurn.consoleSession(OpenApiKeyService.sha256("console:" + agent.getId() + ":"
                        + request.getAccount() + ":" + request.getNewConversationId()));
            }
            java.util.Map<?, ?> properties = null;
            boolean available = false;
            for (java.util.Map<String, Object> tool : toolRegistry.getToolDefinitions(enabled)) {
                if (tool.get("function") instanceof java.util.Map<?, ?> fn && function.equals(fn.get("name"))) {
                    available = true;
                    if (fn.get("parameters") instanceof java.util.Map<?, ?> schema
                            && schema.get("properties") instanceof java.util.Map<?, ?> props) {
                        properties = props;
                    }
                }
            }
            if (!available) {
                throw new IllegalStateException("智能体没有启用工具 " + function + "，或缺少必需的参数绑定");
            }
            toolRegistry.setCurrentContextAgentId(agent.getId());
            toolRegistry.setWebSearchQuota(request.getWebSearchQuota());
            if (platformToolService != null && "deepseek_web_search".equals(function)) {
                toolRegistry.setCurrentContextDeepSeekKey(platformToolService.resolveDeepSeekSearchKey());
            }
            String bochaKey = toolSecretService.getBochaApiKey(agent.getId());
            if (bochaKey != null && !bochaKey.isBlank()) {
                toolRegistry.setCurrentContextBochaApiKey(bochaKey);
            }
            java.util.Map<String, Object> typed = new java.util.LinkedHashMap<>(arguments);
            if (properties != null) {
                for (var entry : typed.entrySet()) {
                    if (properties.get(entry.getKey()) instanceof java.util.Map<?, ?> p && entry.getValue() instanceof String v) {
                        entry.setValue(typedValue(String.valueOf(p.get("type")), v.strip()));
                    }
                }
            }
            return toolRegistry.execute(function, TRACE_MAPPER.writeValueAsString(typed));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("工具参数无法处理", e);
        } finally {
            toolRegistry.clearCurrentContext();
        }
    }

    /** 工具节点可选的工具和它们的参数名 */
    List<WorkflowChatService.ToolOption> workflowToolOptions() {
        java.util.Map<String, String> labels = new java.util.LinkedHashMap<>();
        java.util.Map<String, String> about = new java.util.HashMap<>();
        java.util.Map<String, String> servers = new java.util.HashMap<>();
        if (platformToolService != null) {
            toolRegistry.setPlatformConfigs(platformToolService.runtimeConfigs());
            toolRegistry.setDisabledPlatformTools(platformToolService.disabledToolCodes());
            toolRegistry.setHttpTools(platformToolService.httpRuntimeSpecs());
            platformToolService.list().forEach(t -> {
                labels.put(t.getCode(), t.getName());
                if (t.getDescription() != null) {
                    about.put(t.getCode(), t.getDescription());
                }
            });
        }
        if (mcpServerService != null) {
            var specs = mcpServerService.runtimeSpecs();
            toolRegistry.setMcpTools(specs);
            specs.forEach(s -> {
                labels.put(s.functionName(), s.title() != null && !s.title().isBlank() ? s.title() : s.toolName());
                servers.put(s.functionName(), s.serverName());
                if (s.description() != null) {
                    about.put(s.functionName(), s.description());
                }
            });
        }
        try {
            java.util.Map<String, WorkflowChatService.ToolOption> options = new java.util.LinkedHashMap<>();
            for (java.util.Map<String, Object> tool : toolRegistry.getToolDefinitions(new java.util.ArrayList<>(labels.keySet()))) {
                if (!(tool.get("function") instanceof java.util.Map<?, ?> fn)) {
                    continue;
                }
                String name = String.valueOf(fn.get("name"));
                List<String> params = fn.get("parameters") instanceof java.util.Map<?, ?> schema
                        && schema.get("properties") instanceof java.util.Map<?, ?> props
                        ? props.keySet().stream().map(String::valueOf).filter(k -> !"session_id".equals(k)).toList()
                        : List.of();
                String description = about.getOrDefault(name, fn.get("description") instanceof String d ? d : "");
                options.put(name, new WorkflowChatService.ToolOption(name, labels.getOrDefault(name, name), params,
                        servers.containsKey(name) ? "mcp" : "platform", servers.get(name), description));
            }
            return List.copyOf(options.values());
        } finally {
            toolRegistry.clearCurrentContext();
        }
    }

    private static Object typedValue(String type, String value) {
        try {
            return switch (type) {
                case "integer" -> Long.valueOf(value);
                case "number" -> new java.math.BigDecimal(value);
                case "boolean" -> Boolean.valueOf(value);
                default -> value;
            };
        } catch (NumberFormatException e) {
            return value;
        }
    }

    /** 智能体保存的工具配置里启用的工具名；从没保存过返回 null（和开放接口一致） */
    static List<String> savedToolNames(String toolsConfig) {
        if (toolsConfig == null || toolsConfig.isBlank()) {
            return null;
        }
        try {
            var root = TRACE_MAPPER.readTree(toolsConfig);
            if (!root.isArray()) {
                return null;
            }
            List<String> names = new java.util.ArrayList<>();
            for (var item : root) {
                String name = item.path("name").asText();
                if (item.path("enabled").asBoolean(true) && !name.isBlank()) {
                    names.add(name);
                }
            }
            return names;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    private static String truncateTokens(String text, int maxTokens) {
        if (estimateTokens(text) <= maxTokens) {
            return text;
        }
        int lo = 0;
        int hi = text.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (estimateTokens(text.substring(0, mid)) <= maxTokens) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return text.substring(0, lo);
    }

    /** FAQ 直答没命中、设置了固定回答时的模型名 */
    public static final String FAQ_MISS_MODEL = "faq-miss";

    /**
     * 智能体打开「FAQ 优先直答」时先匹配 FAQ：命中就直接用标准答案组装回答并写入会话，返回非空。
     * 没命中时按智能体设置：交给模型（返回 null）或返回固定回答。没能完整匹配（没有向量模型、向量调用失败、
     * 首次计算中等）时一律交给模型。没打开、本轮不查知识库、或传了提示词且设置了「传入提示词时不直答」时返回 null。
     */
    private ChatResponse tryFaqDirectAnswer(Agent agent, ChatRequest request, List<String> knowledgeBaseIds,
                                            StreamSink sink, long startTime, ChatTraceContext traceCtx, String prepareStepId) {
        // 调试页带了草稿用草稿，线上用已发布的设置
        com.shimeta.model.FaqDirectSettings.Effective settings =
                com.shimeta.model.FaqDirectSettings.resolve(agent, request.getFaqDirectDraft());
        com.shimeta.model.FaqDecision decision = new com.shimeta.model.FaqDecision();
        decision.setThreshold(settings.threshold());
        request.setFaqDecision(decision);
        if (faqDirectAnswerService == null || !settings.enabled()) {
            return null;
        }
        if (knowledgeBaseIds == null || knowledgeBaseIds.isEmpty()
                || request.getMessage() == null || request.getMessage().isBlank()) {
            decision.setOutcome(com.shimeta.model.FaqDecision.SKIPPED);
            decision.setReason("本轮不查知识库");
            return null;
        }
        if (request.isPromptOverridden() && settings.skipOnPrompt()) {
            decision.setOutcome(com.shimeta.model.FaqDecision.SKIPPED);
            decision.setReason("传了提示词，按设置不直答");
            return null;
        }
        String stepId = traceCtx != null
                ? traceCtx.startStep("FAQ_DIRECT", "FAQ 直答匹配", null, null) : null;
        FaqDirectAnswerService.Outcome outcome;
        try {
            outcome = faqDirectAnswerService.match(knowledgeBaseIds, request.getMessage(), settings.threshold());
        } catch (RuntimeException e) {
            log.warn("FAQ 直答匹配出错，改走正常流程: {}", e.getMessage());
            decision.setOutcome(com.shimeta.model.FaqDecision.TECHNICAL);
            decision.setReason(e.getMessage());
            if (stepId != null) {
                traceCtx.failStep(stepId, e.getMessage(), null);
            }
            return null;
        }
        java.util.Map<String, Object> detail = new java.util.LinkedHashMap<>();
        detail.put("threshold", settings.threshold());
        if (settings.fromDraft()) {
            detail.put("settings", "调试草稿（未发布）");
        }
        detail.put("faqCount", outcome.faqCount());
        if (outcome.topSimilarity() != null) {
            detail.put("topSimilarity", outcome.topSimilarity());
        }
        if (outcome.topQuestion() != null) {
            detail.put("topQuestion", outcome.topQuestion());
        }
        // 匹配诊断：精确 / 向量 / 文字各阶段结果、前两名、分差、向量状态（没跑的阶段是「未执行」）
        if (outcome.diagnostics() != null && !outcome.diagnostics().isEmpty()) {
            detail.put("diagnostics", outcome.diagnostics());
        }
        decision.setTopScore(outcome.topSimilarity());
        decision.setTopQuestion(outcome.topQuestion());
        decision.setReason(outcome.reason());
        if (!outcome.hit()) {
            decision.setOutcome(outcome.technical() ? com.shimeta.model.FaqDecision.TECHNICAL : com.shimeta.model.FaqDecision.MISS);
            boolean fixed = settings.missFixed() && !outcome.technical();
            if (stepId != null) {
                traceCtx.finishStep(stepId, "未命中：" + outcome.reason()
                        + (fixed ? "，返回固定回答" : (settings.missFixed() ? "，未能完整匹配，交给模型" : "，交给模型")), detail);
            }
            if (!fixed) {
                return null;
            }
            if (traceCtx != null && prepareStepId != null) {
                traceCtx.finishStep(prepareStepId, "FAQ 未命中，返回固定回答，不调用模型", java.util.Map.of());
            }
            ChatResponse response = directResponse(agent, request, settings.missReply(), List.of(), List.of(),
                    FAQ_MISS_MODEL, sink, startTime, traceCtx);
            response.setSource("FAQ_MISS");
            return response;
        }
        return commitFaqDirect(agent, request, outcome.match(), decision, detail, stepId, sink, startTime, traceCtx,
                prepareStepId);
    }

    private ChatResponse commitFaqDirect(Agent agent, ChatRequest request, FaqDirectAnswerService.Match m,
                                         com.shimeta.model.FaqDecision decision, java.util.Map<String, Object> detail,
                                         String stepId, StreamSink sink, long startTime, ChatTraceContext traceCtx,
                                         String prepareStepId) {
        decision.setOutcome(com.shimeta.model.FaqDecision.HIT);
        decision.setFaqId(m.faq().getId());
        decision.setKnowledgeBaseId(m.faq().getKnowledgeBaseId());
        decision.setMethod(m.method());
        decision.setTopScore(m.similarity());
        decision.setTopQuestion(m.faq().getQuestion());
        detail.put("faqId", m.faq().getId());
        detail.put("method", m.method());
        if (m.viaAlias()) {
            detail.put("matchedQuestion", m.matchedQuestion());
        }
        if (m.runnerUp() != null) {
            detail.put("runnerUp", m.runnerUp());
        }
        if (traceCtx != null && prepareStepId != null) {
            traceCtx.finishStep(prepareStepId, "FAQ 直答，不调用模型", java.util.Map.of());
        }
        if (stepId != null) {
            traceCtx.finishStep(stepId, (FaqDirectAnswerService.METHOD_EXACT.equals(m.method())
                    ? "命中 · 问题相同"
                    : FaqDirectAnswerService.METHOD_LEXICAL.equals(m.method())
                    ? String.format("命中 · 文字匹配 · 相似度 %.2f", m.similarity())
                    : String.format("命中 · 相似度 %.2f", m.similarity()))
                    + " ·「" + m.faq().getQuestion() + "」"
                    + (m.viaAlias() ? "（相似问法「" + m.matchedQuestion() + "」）" : ""), detail);
        }

        ChatResponse response = directResponse(agent, request, m.faq().getAnswer().strip(), m.images(), m.videos(),
                FAQ_DIRECT_MODEL, sink, startTime, traceCtx);
        response.setSource("FAQ");
        response.setFaqId(m.faq().getId());
        response.setFaqMatch(m.method());
        response.setFaqSimilarity(m.similarity());
        return response;
    }

    /** 不调用模型的回答（FAQ 直答 / 没命中固定回答）：推送、统计、链路快照与写入会话 */
    private ChatResponse directResponse(Agent agent, ChatRequest request, String reply, List<String> images,
                                        List<String> videos, String model, StreamSink sink, long startTime,
                                        ChatTraceContext traceCtx) {
        if (sink != null && !sink.cancelled()) {
            sink.onDelta(reply);
        }
        long latencyMs = System.currentTimeMillis() - startTime;
        if (!request.isEvaluation()) {
            agentService.recordInvocation(agent.getId(), latencyMs, 0, 0, true, false, 0);
        }
        ChatResponse response = new ChatResponse(agent.getId(), agent.getName(), reply, latencyMs, model, 0);
        response.setImages(images);
        response.setVideos(videos);
        response.setPromptTokens(0);
        response.setCachedPromptTokens(0);
        response.setCompletionTokens(0);
        response.setDegraded(false);
        if (traceCtx != null) {
            ChatTrace chatTrace = traceCtx.snapshotOk(model, null, null, null, 0, 0, 0);
            response.setTrace(chatTrace);
            traceCtx.setSerializedTrace(serializeTrace(chatTrace));
        }
        if (request.isEvaluation()) {
            return response;
        }
        AgentConversation conversation = conversationService.appendTurn(
                agent.getId(), request.getConversationId(), request.getAccount(), request.getMessage(), reply,
                model, latencyMs, 0, request.getNewConversationId());
        response.setConversationId(conversation.getId());
        return response;
    }

    private static String serializeTrace(ChatTrace trace) {
        if (trace == null) {
            return null;
        }
        try {
            return TRACE_MAPPER.writeValueAsString(trace);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 取最近 turns 轮问答（每轮 = 用户 + 助手两条消息）。
     * 调用方把本次问题也放进了历史末尾时先去掉（本次问题会单独发送，否则模型会看到两遍）；
     * 结果不以助手消息开头，避免模型看到没有提问的回答。
     */
    static List<ChatMessage> recentTurns(List<ChatMessage> history, int turns, String currentMessage) {
        if (history == null || history.isEmpty() || turns <= 0) {
            return List.of();
        }
        List<ChatMessage> items = history.stream()
                .filter(m -> m != null && m.getRole() != null && m.getContent() != null)
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
        if (!items.isEmpty() && currentMessage != null) {
            ChatMessage last = items.get(items.size() - 1);
            if ("user".equalsIgnoreCase(last.getRole()) && currentMessage.trim().equals(last.getContent().trim())) {
                items.remove(items.size() - 1);
            }
        }
        int from = Math.max(0, items.size() - turns * 2);
        while (from < items.size() && !"user".equalsIgnoreCase(items.get(from).getRole())) {
            from++;
        }
        return List.copyOf(items.subList(from, items.size()));
    }

    // ==================== 平台 AI 助手（不绑定智能体，走模型网关默认路由） ====================

    private static final int ASSISTANT_HISTORY_LIMIT = 12;

    /**
     * 平台 AI 助手对话：不绑定任何智能体，使用模型网关解析出的默认路由；主通道失败时按策略切换降级通道。
     */
    public ChatResponse assistantChat(String userMessage, List<ChatMessage> history) {
        long start = System.currentTimeMillis();
        ChatResponse response = new ChatResponse();
        response.setAgentName("AgentMatrix 助手");
        response.setSource("assistant");
        response.setTimestamp(java.time.LocalDateTime.now());

        List<ChatMessage> recent = history == null ? List.of()
                : history.subList(Math.max(0, history.size() - ASSISTANT_HISTORY_LIMIT), history.size());
        ChatGeneration generation = new ChatGeneration();
        generation.setTemperature(0.5);
        String[] routedModel = new String[1];

        var routeOpt = gatewayService.resolveRoute(null);
        if (routeOpt.isEmpty()) {
            response.setReply("当前还没有可用的大模型通道。请先到「模型网关 → 大语言模型」中添加并启用一个模型通道，然后再来和我对话。");
            response.setDegraded(true);
            response.setLatencyMs(System.currentTimeMillis() - start);
            return response;
        }

        var route = routeOpt.get();
        String instruction = com.shimeta.assistant.AssistantPrompts.chatMode();
        var messages = OpenAiCompatibleClient.toMessages(instruction, userMessage, recent);
        OpenAiCompatibleClient.ChatResult result = callProvider(route.primary(), route.primaryKey(), null, generation,
                route.timeoutMs(), route.maxRetries(), messages, List.of(), routedModel, null);
        if (result == null && route.fallback() != null && gatewayService.hasKey(route.fallback())) {
            log.warn("Assistant primary channel [{}] failed, switching to fallback [{}]",
                    route.primary().getName(), route.fallback().getName());
            result = callProvider(route.fallback(), route.fallbackKey(), null, generation,
                    route.timeoutMs(), route.maxRetries(), messages, List.of(), routedModel, null);
        }

        response.setLatencyMs(System.currentTimeMillis() - start);
        response.setModel(routedModel[0]);
        if (result == null || result.content() == null || result.content().isBlank()) {
            response.setReply("模型通道暂时没有返回结果，请稍后重试，或到「模型网关」中检查通道的连通性。");
            response.setDegraded(true);
            return response;
        }
        response.setReply(cleanAnswer(result.content()));
        response.setTokensUsed(result.totalTokens());
        response.setDegraded(false);
        return response;
    }

    private OpenAiCompatibleClient.ChatResult invokeViaGateway(Agent agent, com.shimeta.model.AgentRouteChoice routeChoice,
                                                               String userMessage,
                                                               List<ChatMessage> history, ChatGeneration generation,
                                                               String livePrompt,
                                                               List<com.shimeta.model.PromptVariable> promptVariables,
                                                               java.util.Map<String, Object> inputs,
                                                               String memorySummary,
                                                               List<java.util.Map<String, Object>> tools,
                                                               List<String> enabledTools,
                                                               List<String> knowledgeBaseIds,
                                                               String[] routedModel, StreamSink sink, RouteTrace trace) {
        ChatGeneration effective = withAgentDefaults(generation, agent);
        return resolveAgentRoute(routeChoice).map(agentRoute -> {
            LlmGatewayService.ResolvedRoute route = agentRoute.route();
            String requestedModel = agentRoute.model();
            trace.routed = true;
            trace.channel = route.primary().getName();
            trace.routeNotice = agentRoute.notice();
            ChatTraceContext traceCtx = ChatTraceContext.current();
            if (traceCtx != null) {
                traceCtx.setRouteMeta(trace.channel, requestedModel, null, trace.routeNotice);
            }
            com.shimeta.model.LlmProvider fallback = route.fallback() != null && gatewayService.hasKey(route.fallback())
                    ? route.fallback() : null;
            // 通道不支持工具调用时不发工具定义，也不在提示词里写工具指引；主备通道分别判断
            boolean primaryTools = LlmGatewayService.supportsTools(route.primary());
            boolean fallbackTools = fallback != null && LlmGatewayService.supportsTools(fallback);
            // 模型自主检索要求主备通道都能调用工具（切到备用通道时用的是同一份提示词），否则退回先检索后回答
            KnowledgeSearchSession knowledge = toolRegistry.currentKnowledgeSession();
            boolean agenticKnowledge = knowledge != null && primaryTools && (fallback == null || fallbackTools);
            List<java.util.Map<String, Object>> effectiveTools = tools;
            if (knowledge != null && !agenticKnowledge) {
                log.info("Agent [{}] uses model-driven knowledge search, but the channel cannot call tools; falling back to retrieving before answering",
                        agent.getName());
                effectiveTools = tools == null ? null : tools.stream().filter(t -> !(t.get("function") instanceof java.util.Map<?, ?> fn
                        && KnowledgeSearchSession.TOOL_NAME.equals(fn.get("name")))).toList();
                toolRegistry.setKnowledgeSession(null);
            }
            List<java.util.Map<String, Object>> primaryToolDefs = primaryTools || effectiveTools == null ? effectiveTools : List.of();
            List<java.util.Map<String, Object>> fallbackToolDefs = fallbackTools ? effectiveTools : List.of();
            if (!primaryTools && tools != null && !tools.isEmpty()) {
                log.info("Channel [{}] does not support tool calls, skipping {} tool definitions",
                        route.primary().getName(), tools.size());
            }
            List<String> layoutTools = primaryTools ? enabledTools : null;
            // 技能靠 load_skill 工具加载，通道不支持工具调用时也不放技能目录
            com.shimeta.skill.SkillSession skills = primaryTools ? toolRegistry.currentSkillSession() : null;
            String skillCatalog = skills != null ? skills.catalog() : null;
            String summaryAppendix = (memorySummary != null && !memorySummary.isBlank())
                    ? "【早期对话记忆摘要】\n" + memorySummary.trim() : null;
            String systemAppendix = joinNonBlank(joinNonBlank(agenticKnowledge ? knowledge.guidance() : null, skillCatalog), summaryAppendix);
            boolean retrieveFirst = !agenticKnowledge;

            // 主备通道都配置了上下文窗口时取较小的那个，切到备用通道时同一份消息也放得下
            ContextWindowPlanner.Plan plan = ContextWindowPlanner.plan(
                    smallerWindow(route.primary(), fallback), effective.getMaxTokens());
            ChatGeneration callGeneration = effective;
            List<ChatMessage> fittedHistory = history;
            PromptLayout layout;
            if (plan == null) {
                layout = buildPromptLayout(livePrompt, agent, userMessage, layoutTools, null, systemAppendix,
                        retrieveFirst, inputs, knowledgeBaseIds, promptVariables);
            } else {
                int toolTokens = Math.max(estimateTokens(toolsJson(primaryToolDefs)), estimateTokens(toolsJson(fallbackToolDefs)));
                // 知识库检索先给技能正文让出一部分（最多输入预算的四分之一，不超过最长那个技能）
                int skillReserve = skills == null ? 0 : Math.min(skills.maxContentTokens(),
                        Math.max(0, plan.inputBudget() / 4));
                layout = buildPromptLayout(livePrompt, agent, userMessage, layoutTools,
                        bare -> plan.inputBudget() - toolTokens - skillReserve
                                - ContextWindowPlanner.messageTokens(bare.system())
                                - ContextWindowPlanner.messageTokens(bare.user())
                                - KNOWLEDGE_FRAME_TOKENS, systemAppendix, retrieveFirst, inputs, knowledgeBaseIds, promptVariables);
                int used = toolTokens + ContextWindowPlanner.messageTokens(layout.system())
                        + ContextWindowPlanner.messageTokens(layout.user());
                if (skills != null) {
                    // 技能正文和历史消息分剩下的空间：技能最多拿一半
                    int reserve = Math.min(skills.maxContentTokens(), Math.max(0, (plan.inputBudget() - used) / 2));
                    skills.setTokenBudget(reserve);
                    used += reserve;
                }
                if (agenticKnowledge) {
                    // 模型自己检索的资料在工具调用过程中才加进来，同样先留出空间：最多拿剩下的一半
                    int reserve = Math.min(KnowledgeSearchSession.DEFAULT_TOTAL_TOKENS, Math.max(0, (plan.inputBudget() - used) / 2));
                    knowledge.setTokenBudget(reserve);
                    used += reserve;
                }
                fittedHistory = ContextWindowPlanner.fitHistory(history, plan.inputBudget() - used);
                callGeneration = effective.copy();
                callGeneration.setMaxTokens(plan.outputTokens());
                log.info("Context window {}: output {} tokens, input ~{} / {} tokens, history {} -> {} messages",
                        plan.window(), plan.outputTokens(), used + ContextWindowPlanner.historyTokens(fittedHistory),
                        plan.inputBudget(), history == null ? 0 : history.size(), fittedHistory == null ? 0 : fittedHistory.size());
            }
            var messages = OpenAiCompatibleClient.toMessages(
                    layout.system(),
                    layout.user(),
                    fittedHistory
            );
            trace.estimatedPromptTokens = messages.stream()
                    .mapToInt(m -> estimateTokens(String.valueOf(m.get("content"))))
                    .sum() + estimateTokens(toolsJson(primaryToolDefs));
            if (retrieveFirst) {
                OpenAiCompatibleClient.ChatResult viaVision = tryVisionAnswer(agent, userMessage, layout,
                        callGeneration, route.timeoutMs(), routedModel, sink, trace);
                if (viaVision != null) {
                    return viaVision;
                }
            }
            OpenAiCompatibleClient.ChatResult result = callProvider(route.primary(), route.primaryKey(),
                    requestedModel, callGeneration, route.timeoutMs(), route.maxRetries(), messages, primaryToolDefs,
                    routedModel, sink, trace);
            if (result != null) {
                return result;
            }
            if (fallback != null) {
                log.warn("Primary LLM channel [{}] failed, switching to fallback [{}]",
                        route.primary().getName(), fallback.getName());
                trace.failoverFrom = route.primary().getName();
                trace.channel = fallback.getName();
                if (traceCtx != null) {
                    traceCtx.setRouteMeta(fallback.getName(), null, trace.failoverFrom, trace.routeNotice);
                    traceCtx.recordInstantStep("ROUTE", "主备通道自动切换", "ok",
                            route.primary().getName() + " → " + fallback.getName(),
                            java.util.Map.of("fromChannel", route.primary().getName(),
                                    "toChannel", fallback.getName(),
                                    "reason", trace.lastError != null ? trace.lastError : "主通道调用失败"));
                }
                // 自己选的备用通道用它的默认模型（选的模型属于主通道）；跟随平台时和以前一样按模型名匹配
                boolean chosenFallback = routeChoice != null && fallback.getId().equals(routeChoice.getFallbackProviderId());
                return callProvider(fallback, route.fallbackKey(),
                        chosenFallback ? null : requestedModel, callGeneration, route.timeoutMs(), route.maxRetries(),
                        messages, fallbackToolDefs, routedModel, sink, trace);
            }
            return null;
        }).orElse(null);
    }

    /**
     * 按需看图（M3）：智能体开了开关、检索到配图、问题要看图才答得出、今天还有次数时，把原图和这一轮的提示词交给图片理解模型回答。
     * 不满足或失败返回 null，照常用文字模型；链路里记一步「按需看图」说明用没用、为什么。
     */
    private OpenAiCompatibleClient.ChatResult tryVisionAnswer(Agent agent, String userMessage, PromptLayout layout,
                                                              ChatGeneration generation, int timeoutMs,
                                                              String[] routedModel, StreamSink sink, RouteTrace trace) {
        if (visionAnswerService == null) {
            return null;
        }
        com.shimeta.service.figure.VisionAnswerService.Decision decision;
        try {
            decision = visionAnswerService.decide(agent, trace.visionDraft, trace.visionLimitDraft,
                    userMessage, RETRIEVED_FIGURES.get());
        } catch (RuntimeException e) {
            log.warn("按需看图判断失败: {}", e.getMessage());
            return null;
        }
        if (decision == null) {
            return null;
        }
        ChatTraceContext traceCtx = ChatTraceContext.current();
        if (!decision.use()) {
            if (traceCtx != null) {
                traceCtx.recordInstantStep("VISION", "按需看图", "skipped", "没有看图：" + decision.reason(),
                        java.util.Map.of("reason", decision.reason()));
            }
            return null;
        }
        java.util.Map<String, Object> detail = new java.util.LinkedHashMap<>();
        detail.put("figureId", decision.figure().figureId());
        if (decision.figure().caption() != null) {
            detail.put("caption", decision.figure().caption());
        }
        detail.put("visionModel", decision.route().provider().getName() + " / " + decision.route().model());
        String stepId = traceCtx == null ? null : traceCtx.startStep("VISION", "按需看图", "把原图交给图片理解模型", detail);
        try {
            String prompt = layout.system() + "\n\n" + layout.user();
            int maxTokens = generation != null && generation.getMaxTokens() != null ? generation.getMaxTokens() : 1024;
            var r = visionAnswerService.answer(agent, decision, prompt, maxTokens, Math.max(timeoutMs, 90000));
            routedModel[0] = r.model();
            trace.channel = r.providerName();
            if (traceCtx != null) {
                traceCtx.setRouteMeta(r.providerName(), r.model(), null, trace.routeNotice);
                detail.put("promptTokens", r.promptTokens());
                detail.put("completionTokens", r.completionTokens());
                detail.put("usedToday", visionAnswerService.usedToday(agent.getId()));
                detail.put("dailyLimit", com.shimeta.service.figure.VisionAnswerService.dailyLimit(agent, trace.visionLimitDraft));
                traceCtx.finishStep(stepId, "已看图回答（" + r.model() + "）", detail);
            }
            if (sink != null && !sink.cancelled()) {
                sink.onDelta(r.content());
            }
            return new OpenAiCompatibleClient.ChatResult(r.content(), r.promptTokens(), r.completionTokens(),
                    r.promptTokens() + r.completionTokens(), null);
        } catch (RuntimeException e) {
            log.warn("按需看图失败，改用文字回答: {}", e.getMessage());
            if (traceCtx != null) {
                detail.put("error", String.valueOf(e.getMessage()));
                traceCtx.failStep(stepId, "看图失败，改用文字回答：" + e.getMessage(), detail);
            }
            return null;
        }
    }

    /** 知识库内容外面的说明文字和每条资料的序号、来源，检索预算里不包含这部分 */
    static final int KNOWLEDGE_FRAME_TOKENS = 150;

    private static Integer smallerWindow(com.shimeta.model.LlmProvider primary, com.shimeta.model.LlmProvider fallback) {
        Integer a = primary != null ? primary.getContextWindow() : null;
        Integer b = fallback != null ? fallback.getContextWindow() : null;
        if (a == null || a <= 0) {
            return b != null && b > 0 ? b : null;
        }
        return b != null && b > 0 ? Math.min(a, b) : a;
    }

    private static String toolsJson(List<java.util.Map<String, Object>> tools) {
        return tools == null || tools.isEmpty() ? "" : String.valueOf(tools);
    }

    /**
     * 一次请求的提示词。模型的提示词缓存按前缀匹配，所以固定内容放 system，
     * 每次都会变的当前时间和检索结果放到最后一条 user 消息里，否则 system 和历史消息都复用不上。
     */
    public record PromptLayout(String system, String user) {}

    public PromptLayout buildPromptLayout(String rawPrompt, Agent agent, String userMessage, List<String> enabledTools) {
        return buildPromptLayout(rawPrompt, agent, userMessage, enabledTools, null);
    }

    /**
     * @param knowledgeBudget 给定不带知识库内容的提示词，返回知识库最多能占多少 token；为空时用默认上限。
     *                        预算太小（放不下一条资料）时不检索
     */
    PromptLayout buildPromptLayout(String rawPrompt, Agent agent, String userMessage, List<String> enabledTools,
                                   java.util.function.ToIntFunction<PromptLayout> knowledgeBudget) {
        return buildPromptLayout(rawPrompt, agent, userMessage, enabledTools, knowledgeBudget, null);
    }

    /** @param skillCatalog 技能目录（名称和适用场景），放在系统提示最后；为空时不放 */
    PromptLayout buildPromptLayout(String rawPrompt, Agent agent, String userMessage, List<String> enabledTools,
                                   java.util.function.ToIntFunction<PromptLayout> knowledgeBudget, String skillCatalog) {
        return buildPromptLayout(rawPrompt, agent, userMessage, enabledTools, knowledgeBudget, skillCatalog, true);
    }

    private static String joinNonBlank(String a, String b) {
        boolean hasA = a != null && !a.isBlank();
        boolean hasB = b != null && !b.isBlank();
        if (hasA && hasB) {
            return a + "\n\n" + b;
        }
        return hasA ? a : (hasB ? b : null);
    }

    /**
     * @param systemAppendix 放在系统提示最后的内容（知识库检索说明、技能目录）；为空时不放
     * @param retrieveFirst  是否在提问前检索知识库；模型自主检索时为 false
     */
    PromptLayout buildPromptLayout(String rawPrompt, Agent agent, String userMessage, List<String> enabledTools,
                                   java.util.function.ToIntFunction<PromptLayout> knowledgeBudget, String systemAppendix,
                                   boolean retrieveFirst) {
        return buildPromptLayout(rawPrompt, agent, userMessage, enabledTools, knowledgeBudget, systemAppendix,
                retrieveFirst, null, agent.getKnowledgeBaseIds());
    }

    /**
     * @param systemAppendix 放在系统提示最后的内容（知识库检索说明、技能目录）；为空时不放
     * @param retrieveFirst  是否在提问前检索知识库；模型自主检索时为 false
     * @param inputs         本轮对话传入的自定义提示词变量值；为空时按变量默认值回退
     */
    PromptLayout buildPromptLayout(String rawPrompt, Agent agent, String userMessage, List<String> enabledTools,
                                   java.util.function.ToIntFunction<PromptLayout> knowledgeBudget, String systemAppendix,
                                   boolean retrieveFirst, java.util.Map<String, Object> inputs, List<String> knowledgeBaseIds) {
        return buildPromptLayout(rawPrompt, agent, userMessage, enabledTools, knowledgeBudget, systemAppendix,
                retrieveFirst, inputs, knowledgeBaseIds, agent.getPromptVariables());
    }

    PromptLayout buildPromptLayout(String rawPrompt, Agent agent, String userMessage, List<String> enabledTools,
                                   java.util.function.ToIntFunction<PromptLayout> knowledgeBudget, String systemAppendix,
                                   boolean retrieveFirst, java.util.Map<String, Object> inputs, List<String> knowledgeBaseIds,
                                   List<com.shimeta.model.PromptVariable> promptVariables) {
        String skillCatalog = systemAppendix;
        String base = firstNonBlank(rawPrompt, agent.getSystemPrompt(), "你是一个通用智能助手。");

        // 1. 获取当前系统真实时间与星期 (标准北京时间 Asia/Shanghai，直接读取服务端时钟，不依赖是否开启时间工具)
        ZoneId zoneId = ZoneId.of("Asia/Shanghai");
        ZonedDateTime now = ZonedDateTime.now(zoneId);
        String dateStr = now.format(DateTimeFormatter.ofPattern("yyyy年MM月dd日"));
        String timeStr = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        String weekday = now.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.CHINESE);

        // 2. 单遍替换内置系统变量 + 自定义变量占位符 (支持 Dify 及通用模版变量规范，避免二次替换)
        java.util.Map<String, String> templateVars = new java.util.LinkedHashMap<>(
                com.shimeta.model.PromptVariable.resolveInputs(promptVariables, inputs, false));
        templateVars.put("system_time", timeStr + " (" + weekday + ")");
        templateVars.put("sys.time", timeStr);
        templateVars.put("time", timeStr);
        templateVars.put("sys.date", dateStr);
        templateVars.put("date", dateStr);
        templateVars.put("today", dateStr + " " + weekday);
        templateVars.put("input", userMessage != null ? userMessage : "");
        String processed = com.shimeta.model.PromptVariable.renderTemplate(base, templateVars);

        // 3. 构建高优先级系统基准时间环境约束（Grounding Time Context），这里不放具体时间，保持 system 固定
        StringBuilder timeContext = new StringBuilder(
                "【系统基准环境】\n" +
                "- 所在时区：Asia/Shanghai (GMT+8 / 北京时间)\n" +
                "【时效性准则】用户消息开头的【当前时间】是您所在物理世界的绝对真实系统时间。在处理涉及“今天”、“现在”、“当前”、“今年”、“本月”或日期相对计算时，必须严格以此时间为准。若调用了联网检索工具（如博查搜索），检索到的互联网文章可能包含历史发布的旧快照，切勿将历史网页的发布时间误认为当前的真实日期！"
        );

        // 若挂载了扩展工具，注入工具调用路由规范，消除模型对时间工具与联网搜索的二义性竞争
        // MCP 工具名是服务自己起的，可能碰巧带 time、检索这些字眼，下面按名称猜内置工具的指引不能算上它们
        List<String> builtinToolNames = enabledTools == null ? List.of()
                : enabledTools.stream().filter(t -> !isMcpToolName(t)).toList();
        if (!builtinToolNames.isEmpty()) {
            boolean hasTime = builtinToolNames.stream().anyMatch(t -> t.contains("时间") || t.contains("time") || t.contains("时区") || t.contains("星期"));
            boolean hasDeepSeekSearch = builtinToolNames.stream().anyMatch(t -> t.contains("DeepSeek") || t.contains("deepseek"));
            boolean hasBocha = builtinToolNames.stream().anyMatch(t -> t.contains("bocha")
                    || ((t.contains("联网") || t.contains("检索")) && !t.contains("DeepSeek") && !t.contains("deepseek")));

            StringBuilder toolGuide = new StringBuilder("\n\n【工具调用指引规范】\n");
            if (hasTime) {
                toolGuide.append("- 当前智能体已装配时间工具集（包含获取当前时间、星期几计算器等）。当用户询问“今天多少号”、“今天几号”、“现在几点”、“当前日期”等本地时序问题时，可直接参考系统基准时间或优先调用 `time_get_current_time` 工具，严禁使用联网搜索查询当前本地系统时间！\n");
            }
            if (builtinToolNames.contains("热榜工具") || builtinToolNames.contains("hot_list")) {
                toolGuide.append("- 查询平台热搜、热榜时优先调用 hot_list，按原排名回答。没有发布时间时请勿推测，不能将抓取时间或提问时间写成发布时间。\n");
            }
            if (hasBocha || hasDeepSeekSearch) {
                List<String> searchTools = new java.util.ArrayList<>();
                if (hasBocha) {
                    searchTools.add("`bocha_web_search`");
                }
                if (hasDeepSeekSearch) {
                    searchTools.add("`deepseek_web_search`");
                }
                toolGuide.append("- 联网检索工具（").append(String.join("、", searchTools))
                        .append("）仅用于查询外部最新新闻、实时天气或全网事实，切勿使用联网检索来查问当前的本地系统时间！");
                if (searchTools.size() > 1) {
                    toolGuide.append("同一问题只需调用其中一个联网检索工具。");
                }
                toolGuide.append("\n");
            }
            timeContext.append(toolGuide.toString().trim());
        }

        // 注入到系统指令头部，赋予模型确定性的时序与工具调度认知
        String system = timeContext + "\n\n" + processed;
        if (skillCatalog != null && !skillCatalog.isBlank()) {
            system = system + "\n\n" + skillCatalog;
        }

        // 4. 当前时间和知识库检索片段（RAG 上下文）每次都会变，放进 user 消息
        String currentTime = String.format("【当前时间】%s（%s），北京时间 %s", dateStr, weekday, timeStr);
        if (!retrieveFirst) {
            return new PromptLayout(system, buildUserContent(currentTime, null, userMessage));
        }
        if (knowledgeBudget == null) {
            return new PromptLayout(system, buildUserContent(currentTime, retrieveKnowledge(knowledgeBaseIds, userMessage, null), userMessage));
        }
        PromptLayout bare = new PromptLayout(system, buildUserContent(currentTime, null, userMessage));
        int budget = knowledgeBudget.applyAsInt(bare);
        if (budget < ContextWindowPlanner.MIN_KNOWLEDGE_TOKENS) {
            if (knowledgeBaseIds != null && !knowledgeBaseIds.isEmpty()) {
                log.warn("Context window too small for knowledge base content (budget {} tokens), skipping retrieval", budget);
                ChatTraceContext skipTrace = ChatTraceContext.current();
                if (skipTrace != null) {
                    skipTrace.recordInstantStep("KB_RETRIEVE", "知识库检索", "skipped",
                            String.format("已跳过：提示词占满上下文，剩余 %d tokens，低于 %d tokens 门槛", budget, ContextWindowPlanner.MIN_KNOWLEDGE_TOKENS),
                            java.util.Map.of("remainingTokens", budget, "minTokens", ContextWindowPlanner.MIN_KNOWLEDGE_TOKENS));
                }
            }
            return bare;
        }
        return new PromptLayout(system, buildUserContent(currentTime, retrieveKnowledge(knowledgeBaseIds, userMessage, budget), userMessage));
    }

    private static String buildUserContent(String currentTime, String knowledge, String userMessage) {
        StringBuilder content = new StringBuilder(currentTime).append("\n\n");
        if (knowledge != null && !knowledge.isBlank()) {
            content.append(knowledge.trim()).append("\n\n");
        }
        return content.append("【用户问题】\n").append(userMessage).toString();
    }

    private String retrieveKnowledge(List<String> knowledgeBaseIds, String userMessage, Integer maxContextTokens) {
        KnowledgeBaseService.RetrievalContext retrieval = maxContextTokens == null
                ? knowledgeBaseService.buildRetrieval(knowledgeBaseIds, userMessage)
                : knowledgeBaseService.buildRetrieval(knowledgeBaseIds, userMessage, maxContextTokens);
        if (retrieval == null) {
            return "";
        }
        if (retrieval.faqImages() != null && !retrieval.faqImages().isEmpty()) {
            RETRIEVED_FAQ_IMAGES.set(retrieval.faqImages());
        }
        if (retrieval.faqVideos() != null && !retrieval.faqVideos().isEmpty()) {
            RETRIEVED_FAQ_VIDEOS.set(retrieval.faqVideos());
        }
        if (retrieval.figures() != null && !retrieval.figures().isEmpty()) {
            RETRIEVED_FIGURES.set(retrieval.figures());
        }
        if (retrieval.entities() != null) {
            RETRIEVED_ENTITIES.set(retrieval.entities());
        }
        if ((retrieval.text() == null || retrieval.text().isBlank()) && retrieval.noEvidence()) {
            return NO_EVIDENCE_NOTICE;
        }
        return retrieval.text();
    }

    /**
     * 答案核对（v2.3.0 第四批）：回答里的名称和知识库的结构化条目对一下。
     * 名单外的已知名称、名单里漏掉的、资料里找不到的名称，写进调用链「答案核对」一步（只提示，不改回答）。
     */
    static com.shimeta.service.entity.EntityQuery.Check checkAgainstEntities(String reply,
                                                                            com.shimeta.service.entity.KnowledgeEntityService.Answer entities) {
        if (entities == null || reply == null || reply.isBlank()) {
            return null;
        }
        var check = com.shimeta.service.entity.EntityQuery.check(reply, entities.listedNames(), entities.knownNames());
        ChatTraceContext traceCtx = ChatTraceContext.current();
        if (traceCtx != null && (entities.result() != null || !check.unknown().isEmpty())) {
            java.util.Map<String, Object> detail = new java.util.LinkedHashMap<>();
            detail.put("listed", entities.listedNames().size());
            detail.put("extraNames", check.extra());
            detail.put("missingNames", check.missing().stream().limit(20).toList());
            detail.put("unknownNames", check.unknown());
            String summary = check.clean() ? "回答里的名称都在资料里"
                    : String.join(" · ", java.util.stream.Stream.of(
                            check.unknown().isEmpty() ? null : "资料里没有：" + String.join("、", check.unknown()),
                            check.extra().isEmpty() ? null : "名单外：" + String.join("、", check.extra()),
                            check.missing().isEmpty() ? null : "漏了 " + check.missing().size() + " 个")
                    .filter(java.util.Objects::nonNull).toList());
            traceCtx.recordInstantStep("CHECK", "答案核对", check.clean() ? "ok" : "skipped", summary, detail);
        }
        if (!check.unknown().isEmpty()) {
            log.info("答案核对：回答里有资料中没有的名称 {}", check.unknown());
        }
        return check;
    }

    /** 绑了知识库、检索也正常，但没有相关资料时放进提示词：不让模型编造店名、型号这类只有资料里才有的信息 */
    static final String NO_EVIDENCE_NOTICE = "【知识库检索结果】本次没有检索到和问题相关的资料。"
            + "不要编造只有资料里才会有的具体信息（例如店铺或产品名称、楼层位置、型号、价格、电话、营业时间），"
            + "请按智能体本身的流程规则处理。";

    /**
     * 请求里没带的温度、最大标记、Top P 用智能体保存的值（调试页关掉开关、开放接口只传部分参数时，和线上一致）。
     * 思考模式由调用方明确给出（调试草稿的「跟随模型默认」就是不传），这里不补。
     */
    static ChatGeneration withAgentDefaults(ChatGeneration generation, Agent agent) {
        if (generation == null) {
            ChatGeneration g = new ChatGeneration();
            g.setTemperature(agent.getTemperature());
            g.setTopP(agent.getTopP());
            g.setMaxTokens(agent.getMaxTokens());
            g.setThinking(agent.resolveThinking());
            return g;
        }
        if (generation.getTemperature() != null && generation.getTopP() != null && generation.getMaxTokens() != null) {
            return generation;
        }
        ChatGeneration g = generation.copy();
        if (g.getTemperature() == null) {
            g.setTemperature(agent.getTemperature());
        }
        if (g.getTopP() == null) {
            g.setTopP(agent.getTopP());
        }
        if (g.getMaxTokens() == null) {
            g.setMaxTokens(agent.getMaxTokens());
        }
        return g;
    }

    private ChatGeneration fromAgent(Agent agent) {
        ChatGeneration generation = new ChatGeneration();
        generation.setTemperature(agent.getTemperature());
        generation.setTopP(agent.getTopP());
        generation.setMaxTokens(agent.getMaxTokens());
        generation.setThinking(agent.resolveThinking());
        return generation;
    }

    private OpenAiCompatibleClient.ChatResult callProvider(com.shimeta.model.LlmProvider provider,
                                                           String apiKey, String requestedModel, ChatGeneration generation,
                                                           int timeoutMs, int maxRetries,
                                                           List<java.util.Map<String, Object>> messages,
                                                           List<java.util.Map<String, Object>> tools,
                                                           String[] routedModel, StreamSink sink) {
        return callProvider(provider, apiKey, requestedModel, generation, timeoutMs, maxRetries, messages, tools,
                routedModel, sink, null);
    }

    private OpenAiCompatibleClient.ChatResult callProvider(com.shimeta.model.LlmProvider provider,
                                                           String apiKey, String requestedModel, ChatGeneration generation,
                                                           int timeoutMs, int maxRetries,
                                                           List<java.util.Map<String, Object>> messages,
                                                           List<java.util.Map<String, Object>> tools,
                                                           String[] routedModel, StreamSink sink, RouteTrace trace) {
        String model = pickModel(provider, requestedModel);
        routedModel[0] = model;
        int attempts = Math.max(1, maxRetries + 1);
        // 记录是否已向调用方推送过内容：推送之后失败就不能再重试或降级，否则两次输出会拼在一起
        java.util.concurrent.atomic.AtomicBoolean emitted = new java.util.concurrent.atomic.AtomicBoolean(false);
        for (int i = 0; i < attempts; i++) {
            try {
                generation.setProviderProtocol(provider.getProtocol());
                if (provider.getProtocol() == com.shimeta.model.LlmProtocolType.CUSTOM_HTTP) {
                    log.info("Gateway routing agent chat via custom HTTP endpoint [{}]", provider.getName());
                    return customHttpClient.chat(provider, messages, generation, timeoutMs);
                }
                log.info("Gateway routing agent chat via [{}] model [{}] with {} tools", provider.getName(), model, tools != null ? tools.size() : 0);
                var customHeaders = LlmGatewayService.parseCustomHeaders(provider.getCustomConfig());
                boolean defaultWebSearch = LlmGatewayService.isWebSearchEnabled(provider);
                if (sink != null) {
                    return openAiClient.chatWithToolsStreaming(provider.getBaseUrl(), apiKey, model, customHeaders,
                            defaultWebSearch, messages, tools, toolRegistry, generation, timeoutMs,
                            text -> {
                                emitted.set(true);
                                sink.onDelta(text);
                            },
                            sink::cancelled, maxToolRounds());
                }
                return openAiClient.chatWithTools(provider.getBaseUrl(), apiKey, model, customHeaders, defaultWebSearch,
                        messages, tools, toolRegistry, generation, timeoutMs, maxToolRounds());
            } catch (Exception ex) {
                if (emitted.get()) {
                    throw new StreamInterruptedException("模型通道在输出过程中中断: " + ex.getMessage(), ex);
                }
                log.warn("Gateway channel [{}] attempt {} failed: {}", provider.getName(), i + 1, ex.getMessage());
                if (trace != null) {
                    trace.lastError = ex.getMessage();
                }
            }
        }
        return null;
    }

    private String pickModel(com.shimeta.model.LlmProvider provider, String requested) {
        if (requested != null && !requested.isBlank()
                && provider.getModels() != null
                && java.util.Arrays.stream(provider.getModels().split("[,，]"))
                .map(String::trim)
                .anyMatch(item -> item.equalsIgnoreCase(requested.trim()))) {
            return requested.trim();
        }
        if (provider.getDefaultModel() != null && !provider.getDefaultModel().isBlank()) {
            return provider.getDefaultModel();
        }
        return requested;
    }

    private static boolean hasTool(List<java.util.Map<String, Object>> tools, String functionName) {
        return tools != null && tools.stream().anyMatch(tool -> tool.get("function") instanceof java.util.Map<?, ?> fn
                && functionName.equals(fn.get("name")));
    }

    private String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    public static String cleanAnswer(String answer) {
        if (answer == null || answer.isBlank()) {
            return answer;
        }
        return answer
                .replaceAll("\\[\\d+\\]", "")
                .replaceAll("【\\d+】", "")
                .replaceAll("[¹²³⁴⁵⁶⁷⁸⁹⁰]+", "")
                .trim();
    }

    static final String NO_CHANNEL_MESSAGE = "当前没有可用的模型通道，请到「模型网关 → 大语言模型」启用一个通道并测试连通后再试";

    /**
     * 模型调用失败时给调用方的异常：消息里带具体原因（通道返回的错误、超时等），调试页和开放接口直接显示。
     * 不生成任何模拟或兜底回复
     */
    static ModelCallException modelFailure(Exception cause) {
        if (cause instanceof ModelCallException m) {
            return m;
        }
        if (cause instanceof ChannelCallException) {
            return new ModelCallException(cause.getMessage(), cause);
        }
        String reason = cause != null && cause.getMessage() != null && !cause.getMessage().isBlank()
                ? cause.getMessage() : cause != null ? cause.getClass().getSimpleName() : null;
        if (reason == null) {
            return new ModelCallException(NO_CHANNEL_MESSAGE, null);
        }
        if (reason.length() > 300) {
            reason = reason.substring(0, 300) + "…";
        }
        return new ModelCallException("模型调用失败：" + reason, cause);
    }

    /**
     * 模型调用失败（没有可用通道、通道报错、超时、没有返回内容）。继承 IllegalStateException，
     * 已有按 IllegalStateException 处理的调用方照常显示消息；开放接口据此和权限类拒绝区分开
     */
    public static class ModelCallException extends IllegalStateException {
        public ModelCallException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static List<String> normalizeIdList(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (String id : ids) {
            if (id != null && !id.isBlank()) {
                out.add(id.trim());
            }
        }
        return List.copyOf(out);
    }

    private String extractBochaApiKey(java.util.Map<String, Object> toolConfigs) {
        if (toolConfigs != null) {
            Object bochaObj = toolConfigs.get("bochaApiKey");
            if (bochaObj != null && !bochaObj.toString().isBlank()) {
                return bochaObj.toString().trim();
            }
            Object apiObj = toolConfigs.get("apiKey");
            if (apiObj != null && !apiObj.toString().isBlank()) {
                return apiObj.toString().trim();
            }
        }
        return null;
    }
}
