package com.shimeta.service;

import com.shimeta.config.PublicUrlResolver;
import com.shimeta.model.Agent;
import com.shimeta.model.AgentStatus;
import com.shimeta.model.ApiResponse;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.ChatResponse;
import com.shimeta.model.GuardrailPolicy;
import com.shimeta.model.OpenApiChatRequest;
import com.shimeta.model.OpenApiKey;
import com.shimeta.repository.AgentRepository;
import com.shimeta.repository.GuardrailPolicyRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.security.OpenApiContext;
import com.shimeta.security.OpenApiScopes;
import com.shimeta.security.guardrail.ContentGuardService;
import com.shimeta.security.guardrail.InputGuardResult;
import com.shimeta.security.guardrail.OutputGuardResult;
import com.shimeta.security.guardrail.StreamingSlidingWindowGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

@Service
public class OpenChatService {

    // 普通凭证可能留有历史起点。仅分享链接沿用固定起点，开放调用由智能体变量提供。
    static String fixedNavigationOrigin(OpenApiKey key) {
        return OpenApiKeyService.MANAGED_BY_SHARE_LINK.equals(key.getManagedBy())
                ? key.getNavigationDeviceId() : null;
    }


    private static final Logger log = LoggerFactory.getLogger(OpenChatService.class);
    /** 一次对话请求最多指定的知识库数量 */
    static final int MAX_REQUEST_KNOWLEDGE_BASES = 10;
    private static final int KB_AUDIT_MAX_CHARS = 500;

    /** system_prompt 最大字符数 */
    static final int MAX_SYSTEM_PROMPT_CHARS = 8000;
    static final String PROMPT_MODE_REPLACE = "replace";
    static final String PROMPT_MODE_APPEND = "append";
    private static final int PROMPT_AUDIT_HEAD_CHARS = 100;

    /** 审计里记录本次覆盖提示词：方式、长度和前 100 字，不存全文 */
    static String promptOverrideAuditDetail(String mode, String prompt) {
        String oneLine = prompt.replaceAll("\\s+", " ").strip();
        String head = oneLine.length() > PROMPT_AUDIT_HEAD_CHARS ? oneLine.substring(0, PROMPT_AUDIT_HEAD_CHARS) + "…" : oneLine;
        return "prompt_override=" + mode + ",len=" + prompt.length() + ",head=" + head;
    }

    /** 本轮实际使用的提示词主体：replace 直接用传入的；append 接在智能体提示词之后 */
    static String composePrompt(String agentPrompt, String mode, String override) {
        if (PROMPT_MODE_APPEND.equals(mode) && agentPrompt != null && !agentPrompt.isBlank()) {
            return agentPrompt.stripTrailing() + "\n\n" + override;
        }
        return override;
    }

    /** 回答来源：faq（FAQ 直答）、faq_miss（FAQ 没命中，返回了固定回答），这两种都没调用模型；其余为 model */
    static String answerSource(ChatResponse resp) {
        if ("FAQ".equals(resp.getSource())) {
            return "faq";
        }
        if ("DEEP".equals(resp.getSource())) {
            return "deep";
        }
        return "FAQ_MISS".equals(resp.getSource()) ? "faq_miss" : "model";
    }

    private static String joinAudit(String a, String b) {
        if (a == null) {
            return b;
        }
        return b == null ? a : a + "; " + b;
    }

    /** 审计里记录本次指定的知识库，超长截断；[] 记为本次不使用知识库 */
    static String knowledgeBaseAuditDetail(List<String> ids) {
        String detail = "kb_override=" + (ids.isEmpty() ? "[]（本次不使用知识库）" : String.join(",", ids));
        return detail.length() > KB_AUDIT_MAX_CHARS ? detail.substring(0, KB_AUDIT_MAX_CHARS) + "…" : detail;
    }

    private final AgentRepository agentRepository;
    private final AiChatService aiChatService;
    private final ResourceAuthorizationService authorizationService;
    private final GuardrailPolicyRepository policyRepository;
    private final AuditRecorder auditRecorder;
    private final UsageRecorder usageRecorder;
    private final ObjectMapper objectMapper;
    private final ContentGuardService contentGuardService;
    private final AgentConversationService conversationService;
    private final PublicUrlResolver publicUrlResolver;
    private PlatformSettingService platformSettingService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPlatformSettingService(PlatformSettingService platformSettingService) {
        this.platformSettingService = platformSettingService;
    }

    private TerminalControlService terminalControlService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTerminalControlService(TerminalControlService terminalControlService) {
        this.terminalControlService = terminalControlService;
    }

    public OpenChatService(AgentRepository agentRepository,
                           AiChatService aiChatService,
                           ResourceAuthorizationService authorizationService,
                           GuardrailPolicyRepository policyRepository,
                           AuditRecorder auditRecorder,
                           UsageRecorder usageRecorder,
                           ObjectMapper objectMapper,
                           ContentGuardService contentGuardService,
                           AgentConversationService conversationService,
                           PublicUrlResolver publicUrlResolver) {
        this.agentRepository = agentRepository;
        this.aiChatService = aiChatService;
        this.authorizationService = authorizationService;
        this.policyRepository = policyRepository;
        this.auditRecorder = auditRecorder;
        this.usageRecorder = usageRecorder;
        this.objectMapper = objectMapper;
        this.contentGuardService = contentGuardService;
        this.conversationService = conversationService;
        this.publicUrlResolver = publicUrlResolver;
    }

    public Object chat(OpenApiChatRequest request, HttpServletRequest httpRequest) {
        return chat(request, httpRequest, null);
    }

    /**
     * @param onCompleted 模型回答完成后回调（流式时在后台线程里调用），用于调用方另外统计用量，例如分享链接；可以为空。
     *                    只在拿到回答时调用，调用前被拒绝（权限、护栏）或调用失败时不调用
     */
    public Object chat(OpenApiChatRequest request, HttpServletRequest httpRequest,
                       java.util.function.Consumer<ChatResponse> onCompleted) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || ctx.getKey() == null) {
            return error(HttpStatus.UNAUTHORIZED, "key_invalid", "未提供有效的开放凭证");
        }
        if (!ctx.hasScope(OpenApiScopes.CHAT)) {
            auditRecorder.record("chat.denied", "AGENT", request.getAgentId(), "DENIED", "scope_missing", "MEDIUM", null);
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证没有 chat 权限");
        }

        Agent agent = resolveAgent(request, ctx);
        if (agent == null) {
            return error(HttpStatus.FORBIDDEN, "agent_out_of_scope", "未指定智能体，或该智能体不在凭证范围内");
        }
        if (agent.getStatus() != AgentStatus.RUNNING) {
            return error(HttpStatus.FORBIDDEN, "agent_not_running", "智能体未处于运行状态");
        }
        CurrentActor actor = ctx.asActor();
        if (!authorizationService.canRunAgent(actor, agent)) {
            auditRecorder.record("chat.denied", "AGENT", agent.getId(), "DENIED", "agent_out_of_scope", "MEDIUM", null);
            return error(HttpStatus.FORBIDDEN, "agent_out_of_scope", "无权调用该智能体");
        }
        List<String> requestedKnowledgeBases = request.getKnowledgeBaseIds();
        List<String> knowledgeBaseOverride = null;
        if (requestedKnowledgeBases == null) {
            try {
                authorizationService.checkAgentKnowledgeBaseDependencies(agent);
            } catch (IllegalStateException e) {
                auditRecorder.record("chat.denied", "AGENT", agent.getId(), "DENIED", "dependency_invalid", "HIGH", e.getMessage());
                return error(HttpStatus.FORBIDDEN, "dependency_invalid", e.getMessage());
            }
        } else {
            if (requestedKnowledgeBases.stream().anyMatch(id -> id == null || id.isBlank())) {
                return error(HttpStatus.BAD_REQUEST, "invalid_knowledge_base_ids", "知识库 ID 不能为空");
            }
            knowledgeBaseOverride = requestedKnowledgeBases.stream().map(String::strip).distinct().toList();
            // 每个库都要单独检索一次，限制数量，避免一次请求放大成大量检索和外部调用
            if (knowledgeBaseOverride.size() > MAX_REQUEST_KNOWLEDGE_BASES) {
                return error(HttpStatus.BAD_REQUEST, "too_many_knowledge_bases",
                        "一次最多指定 " + MAX_REQUEST_KNOWLEDGE_BASES + " 个知识库");
            }
            if (!knowledgeBaseOverride.isEmpty()) {
                if (!ctx.hasScope(OpenApiScopes.KB_READ)) {
                    return error(HttpStatus.FORBIDDEN, "scope_missing", "指定知识库需要 kb:read 权限");
                }
                try {
                    authorizationService.checkRequestedKnowledgeBases(actor, knowledgeBaseOverride);
                } catch (IllegalStateException e) {
                    auditRecorder.record("chat.denied", "AGENT", agent.getId(), "DENIED", "kb_out_of_scope", "HIGH",
                            knowledgeBaseAuditDetail(knowledgeBaseOverride));
                    return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", e.getMessage());
                } catch (IllegalArgumentException e) {
                    auditRecorder.record("chat.denied", "AGENT", agent.getId(), "DENIED", "mixed_knowledge_sources", "MEDIUM",
                            knowledgeBaseAuditDetail(knowledgeBaseOverride));
                    return error(HttpStatus.BAD_REQUEST, "mixed_knowledge_sources", e.getMessage());
                }
            }
        }
        // 本次指定了知识库时，成功调用的审计里记下实际用了哪些库，便于事后追查
        String invokeAuditDetail = knowledgeBaseOverride != null ? knowledgeBaseAuditDetail(knowledgeBaseOverride) : null;

        // 本轮覆盖提示词：没传或只有空白时沿用智能体提示词；传了必须是智能体所有者允许的
        String promptOverride = request.getSystemPrompt() != null && !request.getSystemPrompt().isBlank()
                ? request.getSystemPrompt().strip() : null;
        String promptMode = PROMPT_MODE_REPLACE;
        if (promptOverride != null) {
            String rawMode = request.getPromptMode();
            promptMode = rawMode == null || rawMode.isBlank() ? PROMPT_MODE_REPLACE : rawMode.strip().toLowerCase(Locale.ROOT);
            if (!PROMPT_MODE_REPLACE.equals(promptMode) && !PROMPT_MODE_APPEND.equals(promptMode)) {
                return error(HttpStatus.BAD_REQUEST, "invalid_prompt_mode", "prompt_mode 只能是 replace 或 append");
            }
            if (!agent.isApiPromptOverrideEnabled()) {
                auditRecorder.record("chat.denied", "AGENT", agent.getId(), "DENIED", "prompt_override_disabled", "MEDIUM",
                        promptOverrideAuditDetail(promptMode, promptOverride));
                return error(HttpStatus.FORBIDDEN, "prompt_override_disabled",
                        "该智能体未允许接口覆盖提示词，请在智能体「访问入口 → 后端服务 API」打开「允许接口覆盖提示词」");
            }
            if (promptOverride.length() > MAX_SYSTEM_PROMPT_CHARS) {
                return error(HttpStatus.BAD_REQUEST, "system_prompt_too_long",
                        "system_prompt 最多 " + MAX_SYSTEM_PROMPT_CHARS + " 字，本次 " + promptOverride.length() + " 字");
            }
            invokeAuditDetail = joinAudit(invokeAuditDetail, promptOverrideAuditDetail(promptMode, promptOverride));
        }

        GuardrailPolicy policy = policyRepository.findById(ctx.getOwner().getId())
                .or(() -> policyRepository.findById("GLOBAL"))
                .orElse(null);
        if (policy != null && Boolean.TRUE.equals(policy.getKillSwitch())) {
            auditRecorder.record("chat.denied", "AGENT", agent.getId(), "DENIED", "kill_switch", "HIGH", null);
            return error(HttpStatus.FORBIDDEN, "kill_switch", "该开发者的开放调用已被紧急停用");
        }

        // 接入终端的设备管控：单次输入上限（在护栏策略的上限之外再收紧）
        com.shimeta.model.ClientCredential client = ctx.getClient();
        String terminalInputError = terminalControlService != null ? terminalControlService.checkInput(client, request.getMessage()) : null;
        if (terminalInputError != null) {
            auditRecorder.record("chat.denied", "CLIENT", client.getId(), "DENIED", "input_too_long", "MEDIUM", terminalInputError);
            usageRecorder.record("chat", agent.getId(), request.getConversationId(), 422, "input_too_long", 0, 0, 0, null);
            return error(HttpStatus.UNPROCESSABLE_ENTITY, "input_too_long", terminalInputError);
        }

        InputGuardResult inputCheck = contentGuardService.inspectInput(policy, request.getMessage());
        if (inputCheck.isBlocked()) {
            auditRecorder.record("chat.denied", "AGENT", agent.getId(), "DENIED", inputCheck.getReasonCode(), "HIGH", inputCheck.getMatchedTerm());
            return error(HttpStatus.UNPROCESSABLE_ENTITY, inputCheck.getReasonCode(), inputCheck.getMessage());
        }
        if (inputCheck.getAuditType() != null) {
            auditRecorder.record("chat.warning", "AGENT", agent.getId(), "LOGGED", inputCheck.getAuditType(), "MEDIUM", inputCheck.getMatchedTerm());
        }
        if (promptOverride != null) {
            InputGuardResult promptCheck = contentGuardService.inspectSystemPrompt(policy, promptOverride);
            if (promptCheck.isBlocked()) {
                auditRecorder.record("chat.denied", "AGENT", agent.getId(), "DENIED", promptCheck.getReasonCode(), "HIGH",
                        promptCheck.getMatchedTerm());
                return error(HttpStatus.UNPROCESSABLE_ENTITY, promptCheck.getReasonCode(), promptCheck.getMessage());
            }
            if (promptCheck.getAuditType() != null) {
                auditRecorder.record("chat.warning", "AGENT", agent.getId(), "LOGGED", promptCheck.getAuditType(), "MEDIUM",
                        promptCheck.getMatchedTerm());
            }
            promptOverride = promptCheck.getProcessedText();
        }

        ChatRequest chatReq = new ChatRequest();
        chatReq.setKnowledgeBaseOverride(knowledgeBaseOverride);
        chatReq.setAgentId(agent.getId());
        chatReq.setMessage(inputCheck.getProcessedText().trim());
        chatReq.setConversationId(request.getConversationId());
        String endUser = request.getEndUser() != null && !request.getEndUser().isBlank()
                ? request.getEndUser().trim()
                : (request.getUser() != null && !request.getUser().isBlank() ? request.getUser().trim() : "API-Caller");
        String device = fixedNavigationOrigin(ctx.getKey());
        if (request.getDeviceId() != null && !request.getDeviceId().isBlank()
                && !request.getDeviceId().strip().equals(device)) {
            return error(HttpStatus.FORBIDDEN, "navigation_device_mismatch", "导航起点与当前凭证绑定不一致");
        }
        // 凭证没绑定起点时，智能体可以把工具的 device_id 绑定到变量（inputs 传入），同样需要按调用方隔离的会话
        boolean deviceFromVariable = device == null && com.shimeta.tool.ToolParamTurn.parse(agent.getToolsConfig())
                .values().stream().anyMatch(m -> m.containsKey("device_id"));
        if (device == null && !deviceFromVariable) {
            chatReq.setNavigationBinding(new com.shimeta.mcp.NavigationTurn.Binding(null, null));
            if (endUser.startsWith("nav:")) endUser = "user:" + endUser;
        } else {
            // A client-provided user string is not a credential. Scope history and MCP state separately.
            // 分享链接的 user 由平台按访客生成（share:{链接}:{访客}），可以信任，原样保留，访客历史才能找回
            if (!OpenApiKeyService.MANAGED_BY_SHARE_LINK.equals(ctx.getKey().getManagedBy())) {
                endUser = "nav:" + OpenApiKeyService.sha256(ctx.getKey().getId() + ":"
                        + (device != null ? device : "var") + ":" + endUser);
            }
            String conversation = request.getConversationId();
            if (conversation == null || conversation.isBlank()) {
                conversation = AgentConversationService.newConversationId();
                chatReq.setNewConversationId(conversation);
            } else if (!conversationService.belongsToCaller(agent.getId(), conversation, endUser)) {
                return error(HttpStatus.CONFLICT, "navigation_session_mismatch", "当前导航会话不可用，请清空 conversation_id 后重新提问");
            }
            String session = OpenApiKeyService.sha256(endUser + ":" + agent.getId() + ":" + conversation.trim());
            chatReq.setNavigationBinding(new com.shimeta.mcp.NavigationTurn.Binding(device, session));
        }
        chatReq.setAccount(endUser);
        String managedBy = ctx != null && ctx.getKey() != null ? ctx.getKey().getManagedBy() : null;
        chatReq.setChannel(OpenApiKeyService.MANAGED_BY_SHARE_LINK.equals(managedBy) ? "share"
                : OpenApiKeyService.MANAGED_BY_PUBLISH_CHANNEL.equals(managedBy) ? "im" : "api");
        // 上下文记忆：同一调用方带回 conversation_id 时，从已保存的对话里取最近 N 轮。
        // 轮数取智能体设置，且不超过该开发者护栏策略的「最大历史轮数」
        int memoryTurns = agent.resolveMemoryTurns();
        if (policy != null && policy.getMaxHistoryTurns() != null) {
            memoryTurns = Math.min(memoryTurns, Math.max(0, policy.getMaxHistoryTurns()));
        }
        chatReq.setHistory(conversationService.recentHistory(agent.getId(), request.getConversationId(), endUser, memoryTurns));
        chatReq.setPromptOverridden(promptOverride != null);
        chatReq.setPrompt(promptOverride != null
                ? composePrompt(agent.getSystemPrompt(), promptMode, promptOverride) : agent.getSystemPrompt());
        chatReq.setEnabledTools(extractEnabledTools(agent.getToolsConfig()));
        chatReq.setInputs(request.getInputs());
        chatReq.setTraceEnabled(platformSettingService != null && platformSettingService.openApiTraceEnabled());
        try {
            com.shimeta.model.PromptVariable.resolveInputs(agent.getPromptVariables(), request.getInputs(), true);
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_inputs", e.getMessage());
        }

        // 接入终端的设备管控：对话总次数 + 每日次数。所有校验通过、即将调用模型时才占用一次，没拿到回答时退还
        TerminalControlService.CallReservation reservation = client != null && terminalControlService != null
                ? terminalControlService.reserveChatCall(client) : null;
        if (reservation != null && !reservation.allowed()) {
            boolean daily = reservation.hit() == TerminalControlService.LimitHit.DAILY;
            String code = daily ? "daily_call_limit_exceeded" : "call_limit_exceeded";
            String msg = TerminalControlService.limitExceededMessage(reservation);
            auditRecorder.record("chat.denied", "CLIENT", client.getId(), "DENIED", code, "MEDIUM", msg);
            usageRecorder.record("chat", agent.getId(), request.getConversationId(), 429, code, 0, 0, 0, null);
            ResponseEntity.BodyBuilder denied = ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS);
            if (daily) {
                denied.header("Retry-After", String.valueOf(TerminalControlService.secondsUntilTomorrow(java.time.LocalDateTime.now())));
            }
            return denied.body(errorBody(code, msg));
        }
        Runnable releaseCall = () -> {
            if (reservation != null) {
                terminalControlService.releaseChatCall(reservation);
            }
        };
        // 设备管控：联网搜索次数。只在模型真正调用联网搜索工具时计次，用完后对话照常回答，只是不再联网
        TerminalControlService.TerminalWebSearchQuota webQuota = terminalControlService != null
                ? terminalControlService.webSearchQuota(client) : null;
        // 不论有没有终端都统计本次真正完成的联网搜索次数，在响应里告诉调用方这次回答有没有联网
        com.shimeta.tool.WebSearchCounter webCounter = new com.shimeta.tool.WebSearchCounter(webQuota);
        chatReq.setWebSearchQuota(webCounter);

        // FAQ 附图返回完整网址，广告机等终端拿到后可以直接显示
        String publicBaseUrl = publicUrlResolver.baseUrl(httpRequest);
        boolean streaming = "streaming".equalsIgnoreCase(request.getResponseMode());
        if (streaming) {
            return stream(chatReq, agent, policy, publicBaseUrl, onCompleted, releaseCall, webQuota, webCounter, invokeAuditDetail);
        }
        try {
            ChatResponse chatResp = aiChatService.chat(chatReq);
            notifyCompleted(onCompleted, chatResp);
            String rawReply = chatResp.getReply();
            OutputGuardResult outputCheck = contentGuardService.inspectOutput(policy, rawReply);
            if (outputCheck.isBlocked()) {
                auditRecorder.record("chat.output_blocked", "AGENT", agent.getId(), "BLOCKED", outputCheck.getReasonCode(), "HIGH", outputCheck.getMatchedTerm());
                chatResp.setReply("【内容安全告警】智能体回复内容未通过合规安全审核，已被系统拦截。");
            } else {
                chatResp.setReply(outputCheck.getProcessedText());
            }

            Map<String, Object> data = new LinkedHashMap<>();
            data.put("conversation_id", chatResp.getConversationId());
            data.put("message_id", "msg-" + UUID.randomUUID().toString().substring(0, 8));
            data.put("reply", chatResp.getReply());
            data.put("images", outputCheck.isBlocked() ? List.of()
                    : PublicUrlResolver.absolute(chatResp.getImages(), publicBaseUrl));
            data.put("videos", outputCheck.isBlocked() ? List.of()
                    : PublicUrlResolver.absolute(chatResp.getVideos(), publicBaseUrl));
            data.put("attachments", outputCheck.isBlocked() ? List.of() : openAttachments(chatResp, publicBaseUrl));
            data.put("model", chatResp.getModel() != null ? chatResp.getModel() : agent.getModelName());
            data.put("tool_called", chatResp.getToolCalled());
            addNavigation(data, chatResp, outputCheck.isBlocked());
            data.put("answer_source", answerSource(chatResp));
            if (chatResp.getFaqId() != null) {
                data.put("faq_id", chatResp.getFaqId());
            }
            data.put("tokens_used", chatResp.getTokensUsed());
            data.put("latency_ms", chatResp.getLatencyMs());
            data.put("created_at", System.currentTimeMillis() / 1000);
            data.put("request_id", ctx.getRequestId());
            if (outputCheck.isBlocked()) {
                data.put("guardrail", "blocked");
            }
            data.put("web_searched", webCounter.count() > 0);
            data.put("web_search_count", webCounter.count());
            String webLimited = webSearchLimited(webQuota, client);
            if (webLimited != null) {
                data.put("web_search_limited", webLimited);
            }
            auditRecorder.record("chat.invoke", "AGENT", agent.getId(), "SUCCESS", null, "LOW", invokeAuditDetail);
            usageRecorder.record("chat", agent.getId(), chatResp.getConversationId(), 200, null,
                    chatResp.getLatencyMs() != null ? chatResp.getLatencyMs().intValue() : 0,
                    tokens(chatResp.getPromptTokens()), tokens(chatResp.getCompletionTokens()),
                    chatResp.getModel() != null ? chatResp.getModel() : agent.getModelName());
            return ResponseEntity.ok(ApiResponse.ok("success", data));
        } catch (AiChatService.ModelCallException e) {
            releaseCall.run();
            // 模型调用失败：带上具体原因，和权限、依赖类的拒绝区分开
            return error(HttpStatus.BAD_GATEWAY, "upstream_error", e.getMessage());
        } catch (IllegalStateException e) {
            releaseCall.run();
            return error(HttpStatus.FORBIDDEN, "dependency_invalid", e.getMessage());
        } catch (Exception e) {
            releaseCall.run();
            log.error("Open chat error: {}", e.getMessage(), e);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "upstream_error", "模型调用失败");
        }
    }

    public ResponseEntity<ApiResponse<Map<String, Object>>> stopUnsupported(String taskId) {
        return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED)
                .body(errorBody("not_supported", "停止生成尚未接入上游取消，taskId=" + taskId));
    }

    /**
     * 流式输出：模型边生成边推送（经引用角标清理与输出护栏的滑动窗口检查）。
     * 通道不支持流式或走了兜底回复时，拿到完整回复后再一次性输出。
     */
    private static void notifyCompleted(java.util.function.Consumer<ChatResponse> onCompleted, ChatResponse response) {
        if (onCompleted == null || response == null) {
            return;
        }
        try {
            onCompleted.accept(response);
        } catch (Exception e) {
            log.warn("Chat completion callback failed: {}", e.getMessage());
        }
    }

    /** 本次对话的联网搜索被次数拦过时返回 daily / total 并记一条审计，否则返回 null */
    private String webSearchLimited(TerminalControlService.TerminalWebSearchQuota quota,
                                    com.shimeta.model.ClientCredential client) {
        String limitedBy = quota != null ? quota.limitedBy() : null;
        if (limitedBy != null && client != null) {
            auditRecorder.record("chat.web_search_limited", "CLIENT", client.getId(), "DENIED",
                    "daily".equals(limitedBy) ? "daily_web_search_limit_exceeded" : "web_search_limit_exceeded", "LOW",
                    "联网搜索次数已用完，本次对话未联网");
        }
        return limitedBy;
    }

    private Object stream(ChatRequest chatReq, Agent agent, GuardrailPolicy policy, String publicBaseUrl,
                          java.util.function.Consumer<ChatResponse> onCompleted, Runnable releaseCall,
                          TerminalControlService.TerminalWebSearchQuota webQuota,
                          com.shimeta.tool.WebSearchCounter webCounter, String invokeAuditDetail) {
        SseEmitter emitter = new SseEmitter(180_000L);
        // 流式在后台线程执行：带上本次开放调用的上下文，用量、配额与审计才能记到对应的凭证和终端上
        OpenApiContext ctx = OpenApiContext.get();
        // 新会话预先分配 ID，第一段内容里就能带上会话 ID
        String newConversationId = chatReq.getNewConversationId() == null
                ? AgentConversationService.newConversationId() : chatReq.getNewConversationId();
        chatReq.setNewConversationId(newConversationId);
        String convId = conversationService.belongsToAgent(agent.getId(), chatReq.getConversationId())
                ? chatReq.getConversationId().trim() : newConversationId;
        SseWriter writer = new SseWriter(emitter, contentGuardService.createStreamingGuard(policy), agent,
                convId, "msg-" + UUID.randomUUID().toString().substring(0, 8), publicBaseUrl);
        emitter.onCompletion(writer::markClosed);
        emitter.onTimeout(writer::markClosed);
        emitter.onError(e -> writer.markClosed());

        CompletableFuture.runAsync(() -> {
            if (ctx != null) {
                OpenApiContext.set(ctx);
                CurrentActor.set(ctx.asActor());
            }
            StreamingCitationStripper stripper = new StreamingCitationStripper();
            try {
                ChatResponse chatResp = aiChatService.chat(chatReq, new AiChatService.StreamSink() {
                    @Override
                    public void onDelta(String text) {
                        writer.streamed = true;
                        writer.write(stripper.push(text));
                    }

                    @Override
                    public boolean cancelled() {
                        return writer.blocked || writer.closed;
                    }
                });
                notifyCompleted(onCompleted, chatResp);
                writer.write(writer.streamed ? stripper.flush() : chatResp.getReply());
                writer.finish(chatResp, webCounter.count(), webSearchLimited(webQuota, ctx != null ? ctx.getClient() : null));
                if (!writer.blocked) {
                    auditRecorder.record("chat.invoke", "AGENT", agent.getId(), "SUCCESS", null, "LOW", invokeAuditDetail);
                }
                usageRecorder.record("chat", agent.getId(), chatResp.getConversationId(), writer.blocked ? 422 : 200, null,
                        chatResp.getLatencyMs() != null ? chatResp.getLatencyMs().intValue() : 0,
                        tokens(chatResp.getPromptTokens()), tokens(chatResp.getCompletionTokens()),
                        chatResp.getModel() != null ? chatResp.getModel() : agent.getModelName());
            } catch (Exception e) {
                log.error("Open SSE error: {}", e.getMessage(), e);
                releaseCall.run();
                writer.fail();
            } finally {
                OpenApiContext.clear();
                CurrentActor.clear();
            }
        });
        return emitter;
    }

    private static int tokens(Integer value) {
        return value != null ? value : 0;
    }

    /** 单次流式响应的输出状态：经输出护栏后写出 message 事件，命中拦截时发送 guardrail 事件并停止后续输出 */
    private class SseWriter {
        private final SseEmitter emitter;
        private final StreamingSlidingWindowGuard guard;
        private final Agent agent;
        private final String convId;
        private final String msgId;
        private final String publicBaseUrl;
        private final long createdAt = System.currentTimeMillis() / 1000;
        volatile boolean streamed;
        volatile boolean blocked;
        volatile boolean closed;

        SseWriter(SseEmitter emitter, StreamingSlidingWindowGuard guard, Agent agent, String convId, String msgId,
                  String publicBaseUrl) {
            this.emitter = emitter;
            this.guard = guard;
            this.agent = agent;
            this.convId = convId;
            this.msgId = msgId;
            this.publicBaseUrl = publicBaseUrl;
        }

        void markClosed() {
            closed = true;
        }

        synchronized void write(String text) {
            if (blocked || closed || text == null || text.isEmpty()) {
                return;
            }
            List<String> safeChunks = guard.processChunk(text);
            if (guard.isViolationDetected()) {
                block();
                return;
            }
            safeChunks.forEach(this::sendMessage);
        }

        synchronized void finish(ChatResponse chatResp, int webSearchCount, String webSearchLimited) {
            if (!blocked && !closed) {
                String remaining = guard.flush();
                if (guard.isViolationDetected()) {
                    block();
                } else {
                    sendMessage(remaining);
                }
            }
            Map<String, Object> endPayload = new LinkedHashMap<>();
            endPayload.put("event", "message_end");
            addNavigation(endPayload, chatResp, blocked);
            endPayload.put("conversation_id", chatResp.getConversationId() != null ? chatResp.getConversationId() : convId);
            endPayload.put("message_id", msgId);
            endPayload.put("images", blocked ? List.of() : PublicUrlResolver.absolute(chatResp.getImages(), publicBaseUrl));
            endPayload.put("videos", blocked ? List.of() : PublicUrlResolver.absolute(chatResp.getVideos(), publicBaseUrl));
            endPayload.put("attachments", blocked ? List.of() : openAttachments(chatResp, publicBaseUrl));
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("model", chatResp.getModel() != null ? chatResp.getModel() : agent.getModelName());
            metadata.put("tokens_used", chatResp.getTokensUsed() != null ? chatResp.getTokensUsed() : 0);
            metadata.put("latency_ms", chatResp.getLatencyMs() != null ? chatResp.getLatencyMs() : 0);
            metadata.put("tool_called", chatResp.getToolCalled());
            metadata.put("answer_source", answerSource(chatResp));
            if (chatResp.getFaqId() != null) {
                metadata.put("faq_id", chatResp.getFaqId());
            }
            if (blocked) {
                metadata.put("guardrail", "blocked");
            }
            metadata.put("web_searched", webSearchCount > 0);
            metadata.put("web_search_count", webSearchCount);
            if (webSearchLimited != null) {
                metadata.put("web_search_limited", webSearchLimited);
            }
            endPayload.put("metadata", metadata);
            send("message_end", endPayload);
            emitter.complete();
        }

        synchronized void fail() {
            if (!closed) {
                try {
                    emitter.send(SseEmitter.event().name("error").data("{\"event\":\"error\",\"message\":\"模型调用失败\"}"));
                } catch (Exception ignored) {
                    // 调用方已断开
                }
            }
            emitter.complete();
        }

        private void block() {
            blocked = true;
            Map<String, Object> guardPayload = new LinkedHashMap<>();
            guardPayload.put("event", "guardrail");
            guardPayload.put("action", "blocked");
            guardPayload.put("reason", "output_violation");
            guardPayload.put("message", "输出命中敏感内容，流式传输已即时中断");
            send("guardrail", guardPayload);
            auditRecorder.record("chat.output_blocked", "AGENT", agent.getId(), "BLOCKED", "streaming_violation", "HIGH", guard.getViolatedTerm());
        }

        private void sendMessage(String text) {
            if (text == null || text.isEmpty()) {
                return;
            }
            Map<String, Object> chunkPayload = new LinkedHashMap<>();
            chunkPayload.put("event", "message");
            chunkPayload.put("conversation_id", convId);
            chunkPayload.put("message_id", msgId);
            chunkPayload.put("answer", text);
            chunkPayload.put("created_at", createdAt);
            send("message", chunkPayload);
        }

        private void send(String event, Map<String, Object> payload) {
            if (closed) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().name(event).data(objectMapper.writeValueAsString(payload)));
            } catch (Exception e) {
                // 调用方断开连接：停止推送，并通过 cancelled() 让模型停止生成
                closed = true;
            }
        }
    }

    private Agent resolveAgent(OpenApiChatRequest request, OpenApiContext ctx) {
        OpenApiKey key = ctx.getKey();
        List<String> scope = key.getAgentScope();
        String agentId = request.getAgentId();
        if ((agentId == null || agentId.isBlank()) && scope != null && scope.size() == 1) {
            agentId = scope.get(0);
        }
        if (agentId == null || agentId.isBlank()) {
            return null;
        }
        final String finalAgentId = agentId;
        Agent agent = agentRepository.findById(finalAgentId)
                .or(() -> agentRepository.findByCode(finalAgentId))
                .orElse(null);
        if (agent == null) {
            return null;
        }
        if (scope != null && !scope.isEmpty()
                && !scope.contains(agent.getId())
                && (agent.getCode() == null || !scope.contains(agent.getCode()))) {
            return null;
        }
        return agent;
    }

    /** 图文知识库配图：地址带签名和有效期，转成绝对地址；调用方不能显示图片时忽略这个字段即可 */
    static List<Map<String, Object>> openAttachments(ChatResponse response, String publicBaseUrl) {
        return openAttachments(response.getAttachments(), publicBaseUrl);
    }

    /** 开放接口里的图片字段（对话、检索共用）：下划线命名，地址补成完整网址 */
    public static List<Map<String, Object>> openAttachments(List<com.shimeta.model.ChatAttachment> attachments, String publicBaseUrl) {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        if (attachments == null) {
            return out;
        }
        for (com.shimeta.model.ChatAttachment a : attachments) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", a.type());
            m.put("figure_id", a.figureId());
            m.put("document_name", a.documentName());
            m.put("page_number", a.pageNumber());
            m.put("section_title", a.sectionTitle());
            m.put("caption", a.caption());
            m.put("relation_type", a.relationType());
            m.put("url", PublicUrlResolver.absolute(List.of(a.url()), publicBaseUrl).get(0));
            m.put("thumbnail_url", PublicUrlResolver.absolute(List.of(a.thumbnailUrl()), publicBaseUrl).get(0));
            out.add(m);
        }
        return out;
    }

    static void addNavigation(Map<String, Object> payload, ChatResponse response, boolean blocked) {
        var nav = response.getNavigation();
        if (!blocked && nav != null) {
            payload.put("navigation", Map.of("device_id", nav.deviceId(), "poi_id", nav.poiId(),
                    "destination", nav.destination(), "summary", nav.summary(), "map_url", nav.mapUrl()));
        }
    }

    /** 从没保存过工具配置时返回 null（沿用默认内置工具）；保存过的配置按勾选结果返回，全部删掉时为空列表（不带任何工具） */
    private List<String> extractEnabledTools(String toolsConfig) {
        if (toolsConfig == null || toolsConfig.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(toolsConfig);
            if (root.isArray()) {
                List<String> list = new ArrayList<>();
                for (JsonNode item : root) {
                    if (item.path("enabled").asBoolean(true)) {
                        String name = item.path("name").asText();
                        if (!name.isBlank()) {
                            list.add(name);
                        }
                    }
                }
                return list;
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private ResponseEntity<ApiResponse<Map<String, Object>>> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(errorBody(code, message));
    }

    private ApiResponse<Map<String, Object>> errorBody(String code, String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx != null) {
            data.put("request_id", ctx.getRequestId());
        }
        return ApiResponse.error(message, data);
    }
}
