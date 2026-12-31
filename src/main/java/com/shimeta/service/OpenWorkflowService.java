package com.shimeta.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.PublicUrlResolver;
import com.shimeta.model.AgentConversation;
import com.shimeta.model.ApiResponse;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.ClientCredential;
import com.shimeta.model.GuardrailPolicy;
import com.shimeta.model.OpenWorkflowRequest;
import com.shimeta.repository.AgentConversationMessageRepository;
import com.shimeta.repository.AgentConversationRepository;
import com.shimeta.repository.GuardrailPolicyRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.security.OpenApiContext;
import com.shimeta.security.OpenApiScopes;
import com.shimeta.security.guardrail.ContentGuardService;
import com.shimeta.security.guardrail.InputGuardResult;
import com.shimeta.security.guardrail.OutputGuardResult;
import com.shimeta.security.guardrail.StreamingSlidingWindowGuard;
import com.shimeta.workflow.WorkflowDefinition;
import com.shimeta.workflow.WorkflowException;
import com.shimeta.workflow.WorkflowRecord;
import com.shimeta.workflow.WorkflowRecordRepository;
import com.shimeta.workflow.WorkflowVersion;
import com.shimeta.workflow.WorkflowVersionRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 工作流开放接口。和智能体开放接口用同一套内容安全、紧急停用、终端管控、用量和审计；
 * 会话存在智能体会话表里，agent_id 记为「wf:工作流编号」。
 */
@Service
public class OpenWorkflowService {

    private static final Logger log = LoggerFactory.getLogger(OpenWorkflowService.class);
    private static final int HISTORY_TURNS = 10;

    private final WorkflowRecordRepository workflows;
    private final WorkflowVersionRepository versions;
    private final WorkflowChatService runtime;
    private final AgentConversationService conversations;
    private final AgentConversationRepository conversationRepository;
    private final AgentConversationMessageRepository messageRepository;
    private final GuardrailPolicyRepository policies;
    private final ContentGuardService contentGuard;
    private final AuditRecorder audit;
    private final UsageRecorder usage;
    private final PublicUrlResolver publicUrls;
    private final ObjectMapper json = new ObjectMapper();
    private TerminalControlService terminals;

    public OpenWorkflowService(WorkflowRecordRepository workflows, WorkflowVersionRepository versions,
                               WorkflowChatService runtime, AgentConversationService conversations,
                               AgentConversationRepository conversationRepository,
                               AgentConversationMessageRepository messageRepository, GuardrailPolicyRepository policies,
                               ContentGuardService contentGuard, AuditRecorder audit, UsageRecorder usage,
                               PublicUrlResolver publicUrls) {
        this.workflows = workflows;
        this.versions = versions;
        this.runtime = runtime;
        this.conversations = conversations;
        this.conversationRepository = conversationRepository;
        this.messageRepository = messageRepository;
        this.policies = policies;
        this.contentGuard = contentGuard;
        this.audit = audit;
        this.usage = usage;
        this.publicUrls = publicUrls;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTerminalControlService(TerminalControlService terminals) {
        this.terminals = terminals;
    }

    static String agentId(String workflowId) {
        return WorkflowChatService.STANDALONE + workflowId;
    }

    public Object send(String workflowId, OpenWorkflowRequest request, HttpServletRequest http) {
        return send(workflowId, request, http, tokens -> {
        });
    }

    /** @param onTokens 回答完成后告知用掉的 token，分享链接计额度用 */
    public Object send(String workflowId, OpenWorkflowRequest request, HttpServletRequest http,
                       java.util.function.LongConsumer onTokens) {
        OpenApiContext ctx = OpenApiContext.get();
        ResponseEntity<?> denied = check(ctx, workflowId, OpenApiScopes.WORKFLOWS_RUN);
        if (denied != null) {
            return denied;
        }
        WorkflowRecord record = workflows.findById(workflowId).orElseThrow();
        if (!WorkflowRecord.ONLINE.equals(record.getReleaseState())) {
            return error(HttpStatus.CONFLICT, "workflow_offline", "工作流没有上线");
        }
        if (request.message() == null || request.message().isBlank()) {
            return error(HttpStatus.BAD_REQUEST, "invalid_message", "message 不能为空");
        }
        GuardrailPolicy policy = policies.findById(ctx.getOwner().getId()).or(() -> policies.findById("GLOBAL")).orElse(null);
        if (policy != null && Boolean.TRUE.equals(policy.getKillSwitch())) {
            audit.record("chat.denied", "WORKFLOW", workflowId, "DENIED", "kill_switch", "HIGH", null);
            return error(HttpStatus.FORBIDDEN, "kill_switch", "该开发者的开放调用已被紧急停用");
        }
        ClientCredential client = ctx.getClient();
        String tooLong = terminals != null ? terminals.checkInput(client, request.message()) : null;
        if (tooLong != null) {
            audit.record("chat.denied", "CLIENT", client.getId(), "DENIED", "input_too_long", "MEDIUM", tooLong);
            return error(HttpStatus.UNPROCESSABLE_ENTITY, "input_too_long", tooLong);
        }
        InputGuardResult input = contentGuard.inspectInput(policy, request.message());
        if (input.isBlocked()) {
            audit.record("chat.denied", "WORKFLOW", workflowId, "DENIED", input.getReasonCode(), "HIGH", input.getMatchedTerm());
            return error(HttpStatus.UNPROCESSABLE_ENTITY, input.getReasonCode(), input.getMessage());
        }

        String user = request.user() == null || request.user().isBlank() ? "API-Caller" : request.user().strip();
        String device = OpenChatService.fixedNavigationOrigin(ctx.getKey());
        if (ctx.getKey().getManagedBy() == null) {
            // 客户端传的 user 不是凭证，按凭证隔开，别的凭证拿不到这些会话
            user = "key:" + OpenApiKeyService.sha256(ctx.getKey().getId() + ":" + user);
        }
        String given = request.conversationId() == null || request.conversationId().isBlank()
                ? null : request.conversationId().strip();
        if (given != null && !conversations.belongsToCaller(agentId(workflowId), given, user)) {
            return error(HttpStatus.NOT_FOUND, "conversation_not_found", "会话不存在或不属于当前用户");
        }
        String conversation = given != null ? given : AgentConversationService.newConversationId();

        ChatRequest chat = new ChatRequest();
        chat.setMessage(input.getProcessedText().trim());
        chat.setConversationId(given);
        chat.setNewConversationId(conversation);
        chat.setAccount(user);
        String managedBy = ctx.getKey().getManagedBy();
        chat.setChannel(managedBy == null ? "api"
                : OpenApiKeyService.MANAGED_BY_SHARE_LINK.equals(managedBy) ? "share" : "im");
        chat.setInputs(request.inputs());
        chat.setHistory(conversations.recentHistory(agentId(workflowId), given, user,
                policy != null && policy.getMaxHistoryTurns() != null
                        ? Math.min(HISTORY_TURNS, Math.max(0, policy.getMaxHistoryTurns())) : HISTORY_TURNS));
        chat.setNavigationBinding(new com.shimeta.mcp.NavigationTurn.Binding(device,
                OpenApiKeyService.sha256(user + ":" + workflowId + ":" + conversation)));

        TerminalControlService.CallReservation reservation = client != null && terminals != null
                ? terminals.reserveChatCall(client) : null;
        if (reservation != null && !reservation.allowed()) {
            String code = reservation.hit() == TerminalControlService.LimitHit.DAILY
                    ? "daily_call_limit_exceeded" : "call_limit_exceeded";
            String message = TerminalControlService.limitExceededMessage(reservation);
            audit.record("chat.denied", "CLIENT", client.getId(), "DENIED", code, "MEDIUM", message);
            return error(HttpStatus.TOO_MANY_REQUESTS, code, message);
        }
        Runnable release = () -> {
            if (reservation != null) {
                terminals.releaseChatCall(reservation);
            }
        };
        chat.setWebSearchQuota(new com.shimeta.tool.WebSearchCounter(
                terminals != null ? terminals.webSearchQuota(client) : null));

        chat.setMessageId(messageId());
        String baseUrl = publicUrls.baseUrl(http);
        if (!"blocking".equalsIgnoreCase(request.responseMode())) {
            return stream(workflowId, chat, policy, baseUrl, release, onTokens);
        }
        long began = System.currentTimeMillis();
        try {
            WorkflowChatService.Run run = runtime.run(workflowId, chat, null);
            OutputGuardResult output = contentGuard.inspectOutput(policy, run.result().reply());
            String reply = output.isBlocked() ? "【内容安全告警】该生成回复内容未通过合规安全审核，已被系统拦截。"
                    : output.getProcessedText();
            long latency = System.currentTimeMillis() - began;
            finish(workflowId, chat, run, reply, latency, output.isBlocked());
            onTokens.accept(run.result().promptTokens() + run.result().completionTokens());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("conversation_id", run.conversationId());
            data.put("message_id", chat.getMessageId());
            data.put("reply", reply);
            data.putAll(media(run, baseUrl, output.isBlocked()));
            if (!output.isBlocked() && !run.result().options().isEmpty()) {
                data.put("options", run.result().options());
            }
            if (!output.isBlocked() && !run.result().fields().isEmpty()) {
                data.put("fields", run.result().fields());
            }
            data.put("answer_source", "workflow");
            data.put("workflow_version", run.version());
            data.put("tokens_used", run.result().promptTokens() + run.result().completionTokens());
            data.put("latency_ms", latency);
            data.put("created_at", System.currentTimeMillis() / 1000);
            data.put("request_id", ctx.getRequestId());
            if (output.isBlocked()) {
                data.put("guardrail", "blocked");
            }
            return ResponseEntity.ok(ApiResponse.ok("success", data));
        } catch (WorkflowException e) {
            release.run();
            return error((HttpStatus) e.status(), "workflow_offline", e.getMessage());
        } catch (IllegalArgumentException e) {
            release.run();
            return error(HttpStatus.BAD_REQUEST, "invalid_inputs", e.getMessage());
        } catch (Exception e) {
            release.run();
            log.error("Open workflow error: {}", e.getMessage(), e);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "upstream_error", "工作流执行失败");
        }
    }

    /** 写会话、记用量和审计 */
    private void finish(String workflowId, ChatRequest chat, WorkflowChatService.Run run, String reply, long latency,
                        boolean blocked) {
        var result = run.result();
        AgentConversation saved = conversations.appendTurn(agentId(workflowId), chat.getConversationId(),
                chat.getAccount(), chat.getMessage(), reply, result.model() == null ? "workflow" : result.model(),
                latency, result.promptTokens() + result.completionTokens(), run.conversationId());
        if (!blocked) {
            conversations.saveReplyAttachments(saved.getId(), result.images(), result.videos(), run.card(), result.figures());
        }
        audit.record("chat.invoke", "WORKFLOW", workflowId, "SUCCESS", null, "LOW", "v" + run.version());
        usage.record("chat", agentId(workflowId), saved.getId(), blocked ? 422 : 200, null, (int) latency,
                result.promptTokens(), result.completionTokens(), result.model());
    }

    private static Map<String, Object> media(WorkflowChatService.Run run, String baseUrl, boolean blocked) {
        Map<String, Object> media = new LinkedHashMap<>();
        media.put("images", blocked ? List.of()
                : PublicUrlResolver.absolute(run.result().images().stream().distinct().toList(), baseUrl));
        media.put("videos", blocked ? List.of()
                : PublicUrlResolver.absolute(run.result().videos().stream().distinct().toList(), baseUrl));
        media.put("attachments", blocked ? List.of() : OpenChatService.openAttachments(run.result().figures(), baseUrl));
        var card = run.card();
        if (!blocked && card != null) {
            media.put("navigation", Map.of("device_id", card.deviceId(), "poi_id", card.poiId(),
                    "destination", card.destination(), "summary", card.summary(), "map_url", card.mapUrl()));
        }
        return media;
    }

    private static String messageId() {
        return "msg-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    private Object stream(String workflowId, ChatRequest chat, GuardrailPolicy policy, String baseUrl, Runnable release,
                          java.util.function.LongConsumer onTokens) {
        SseEmitter emitter = new SseEmitter(180_000L);
        OpenApiContext ctx = OpenApiContext.get();
        Stream writer = new Stream(emitter, contentGuard.createStreamingGuard(policy), workflowId,
                chat.getNewConversationId(), chat.getMessageId());
        emitter.onCompletion(() -> writer.closed = true);
        emitter.onTimeout(() -> writer.closed = true);
        emitter.onError(e -> writer.closed = true);
        CompletableFuture.runAsync(() -> {
            OpenApiContext.set(ctx);
            CurrentActor.set(ctx.asActor());
            long began = System.currentTimeMillis();
            try {
                WorkflowChatService.Run run = runtime.run(workflowId, chat, new AiChatService.StreamSink() {
                    @Override
                    public void onDelta(String text) {
                        writer.write(text);
                    }

                    @Override
                    public boolean cancelled() {
                        return writer.blocked || writer.closed;
                    }
                });
                writer.flush();
                long latency = System.currentTimeMillis() - began;
                finish(workflowId, chat, run, writer.blocked ? "" : run.result().reply(), latency, writer.blocked);
                onTokens.accept(run.result().promptTokens() + run.result().completionTokens());
                Map<String, Object> end = new LinkedHashMap<>();
                end.put("event", "message_end");
                end.put("conversation_id", run.conversationId());
                end.put("message_id", writer.messageId);
                end.putAll(media(run, baseUrl, writer.blocked));
                if (!writer.blocked && !run.result().options().isEmpty()) {
                    end.put("options", run.result().options());
                }
                if (!writer.blocked && !run.result().fields().isEmpty()) {
                    end.put("fields", run.result().fields());
                }
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("tokens_used", run.result().promptTokens() + run.result().completionTokens());
                metadata.put("latency_ms", latency);
                metadata.put("answer_source", "workflow");
                metadata.put("workflow_version", run.version());
                if (writer.blocked) {
                    metadata.put("guardrail", "blocked");
                }
                end.put("metadata", metadata);
                writer.send("message_end", end);
            } catch (Exception e) {
                log.error("Open workflow SSE error: {}", e.getMessage(), e);
                release.run();
                writer.send("error", Map.of("event", "error",
                        "message", e instanceof IllegalArgumentException || e instanceof WorkflowException
                                ? e.getMessage() : "工作流执行失败"));
            } finally {
                OpenApiContext.clear();
                CurrentActor.clear();
                emitter.complete();
            }
        });
        return emitter;
    }

    /** 回答文字过内容安全后按 message 事件推送 */
    private class Stream {
        private final SseEmitter emitter;
        private final StreamingSlidingWindowGuard guard;
        private final String workflowId;
        private final String conversationId;
        private final String messageId;
        private volatile boolean blocked;
        private volatile boolean closed;

        Stream(SseEmitter emitter, StreamingSlidingWindowGuard guard, String workflowId, String conversationId,
               String messageId) {
            this.emitter = emitter;
            this.guard = guard;
            this.workflowId = workflowId;
            this.conversationId = conversationId;
            this.messageId = messageId;
        }

        synchronized void write(String text) {
            if (blocked || closed || text == null || text.isEmpty()) {
                return;
            }
            List<String> safe = guard.processChunk(text);
            if (guard.isViolationDetected()) {
                block();
                return;
            }
            safe.forEach(this::message);
        }

        synchronized void flush() {
            if (blocked || closed) {
                return;
            }
            String rest = guard.flush();
            if (guard.isViolationDetected()) {
                block();
            } else {
                message(rest);
            }
        }

        private void block() {
            blocked = true;
            send("guardrail", Map.of("event", "guardrail", "action", "blocked", "reason", "output_violation",
                    "message", "触发输出违规内容，流式传输已即时阻断"));
            audit.record("chat.output_blocked", "WORKFLOW", workflowId, "BLOCKED", "streaming_violation", "HIGH",
                    guard.getViolatedTerm());
        }

        private void message(String text) {
            if (text == null || text.isEmpty()) {
                return;
            }
            send("message", Map.of("event", "message", "conversation_id", conversationId, "message_id", messageId,
                    "answer", text));
        }

        synchronized void send(String event, Map<String, Object> payload) {
            if (closed) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().name(event).data(json.writeValueAsString(payload)));
            } catch (Exception e) {
                closed = true;
            }
        }
    }

    private com.shimeta.workflow.WorkflowRunService runLog;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRunLog(com.shimeta.workflow.WorkflowRunService runLog) {
        this.runLog = runLog;
    }

    /** 点赞点踩。只能评自己会话里的回答 */
    public ResponseEntity<?> feedback(String workflowId, String messageId, String rating, String comment, String user) {
        OpenApiContext ctx = OpenApiContext.get();
        ResponseEntity<?> denied = check(ctx, workflowId, OpenApiScopes.WORKFLOWS_RUN);
        if (denied != null) {
            return denied;
        }
        String value = rating == null || rating.isBlank() ? null : rating.strip().toLowerCase();
        if (value != null && !value.equals("up") && !value.equals("down")) {
            return error(HttpStatus.BAD_REQUEST, "invalid_rating", "rating 只能是 up、down 或空");
        }
        String account = user == null || user.isBlank() ? "API-Caller" : user.strip();
        if (ctx.getKey().getManagedBy() == null) {
            account = "key:" + OpenApiKeyService.sha256(ctx.getKey().getId() + ":" + account);
        }
        if (runLog == null || !runLog.feedback(workflowId, messageId, account, value, comment)) {
            return error(HttpStatus.NOT_FOUND, "message_not_found", "没有找到这条回答");
        }
        return ResponseEntity.ok(ApiResponse.ok("success", Map.of("message_id", messageId)));
    }

    private WorkflowTaskService tasks;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTasks(WorkflowTaskService tasks) {
        this.tasks = tasks;
    }

    /** 单次任务：blocking 等结果（最多 120 秒），async 马上返回编号 */
    public ResponseEntity<?> task(String workflowId, WorkflowTaskService.Item item, String responseMode) {
        return guarded(workflowId, ctx -> {
            var submitted = tasks.enqueue(workflowId, item,
                    new WorkflowTaskService.Origin("api", null, null, ctx, null));
            var future = submitted.result();
            if ("async".equalsIgnoreCase(responseMode)) {
                return Map.of("id", submitted.id(), "status", "QUEUED");
            }
            try {
                return future.get(120, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                return Map.of("id", submitted.id(), "status", "RUNNING");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    public ResponseEntity<?> taskResult(String workflowId, String taskId) {
        return guarded(workflowId, ctx -> {
            var view = tasks.mine(workflowId, taskId, ctx.getKey().getId());
            if (view == null) {
                throw new WorkflowException(HttpStatus.NOT_FOUND, "任务不存在");
            }
            return view;
        });
    }

    public ResponseEntity<?> batch(String workflowId, List<WorkflowTaskService.Item> items) {
        return guarded(workflowId, ctx -> Map.of("batch_id", tasks.batch(workflowId, items, "api", ctx)));
    }

    public ResponseEntity<?> batchResult(String workflowId, String batchId) {
        return guarded(workflowId, ctx -> Map.of("items", tasks.myBatch(workflowId, batchId, ctx.getKey().getId())));
    }

    private ResponseEntity<?> guarded(String workflowId, java.util.function.Function<OpenApiContext, Object> action) {
        OpenApiContext ctx = OpenApiContext.get();
        ResponseEntity<?> denied = check(ctx, workflowId, OpenApiScopes.WORKFLOWS_RUN);
        if (denied != null) {
            return denied;
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("success", action.apply(ctx)));
        } catch (WorkflowException e) {
            return error((HttpStatus) e.status(), "task_rejected", e.getMessage());
        }
    }

    public ResponseEntity<?> info(String workflowId) {
        OpenApiContext ctx = OpenApiContext.get();
        ResponseEntity<?> denied = check(ctx, workflowId, OpenApiScopes.WORKFLOWS_RUN);
        if (denied != null) {
            return denied;
        }
        WorkflowRecord record = workflows.findById(workflowId).orElseThrow();
        WorkflowVersion version = WorkflowRecord.ONLINE.equals(record.getReleaseState())
                ? versions.findById(record.getOnlineVersionId()).orElse(null) : null;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", record.getId());
        data.put("name", record.getName());
        data.put("description", record.getDescription());
        data.put("online", version != null);
        data.put("version", version == null ? null : version.getVersionNo());
        data.put("inputs", version == null ? List.of() : declaredInputs(version.getDefinition()));
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    private Object declaredInputs(String definition) {
        try {
            return json.readValue(definition, WorkflowDefinition.class).nodes().stream()
                    .filter(n -> WorkflowDefinition.START.equals(n.type()))
                    .map(n -> n.config().getOrDefault("inputs", List.of()))
                    .findFirst().orElse(List.of());
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    @Transactional(readOnly = true)
    public ResponseEntity<?> conversations(String workflowId, String user) {
        OpenApiContext ctx = OpenApiContext.get();
        ResponseEntity<?> denied = check(ctx, workflowId, OpenApiScopes.CONVERSATIONS_READ);
        if (denied != null) {
            return denied;
        }
        List<AgentConversation> list = conversationRepository.findByAgentIdOrderByUpdatedAtDesc(agentId(workflowId));
        if (user != null && !user.isBlank()) {
            String account = "key:" + OpenApiKeyService.sha256(ctx.getKey().getId() + ":" + user.strip());
            list = list.stream().filter(c -> account.equals(c.getAccount()) || user.equals(c.getAccount())).toList();
        }
        return ResponseEntity.ok(ApiResponse.ok(list.stream().limit(100).map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.getId());
            m.put("title", c.getTitle());
            m.put("message_count", c.getMessageCount());
            m.put("updated_at", c.getUpdatedAt());
            return m;
        }).toList()));
    }

    @Transactional(readOnly = true)
    public ResponseEntity<?> messages(String workflowId, String conversationId) {
        OpenApiContext ctx = OpenApiContext.get();
        ResponseEntity<?> denied = check(ctx, workflowId, OpenApiScopes.CONVERSATIONS_READ);
        if (denied != null) {
            return denied;
        }
        if (!conversations.belongsToAgent(agentId(workflowId), conversationId)) {
            return error(HttpStatus.NOT_FOUND, "conversation_not_found", "会话不存在");
        }
        // 不返回内部调用链路
        return ResponseEntity.ok(ApiResponse.ok(messageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId)
                .stream().map(m -> {
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("role", m.getRole());
                    out.put("content", m.getContent());
                    out.put("created_at", m.getCreatedAt());
                    return out;
                }).toList()));
    }

    @Transactional
    public ResponseEntity<?> delete(String workflowId, String conversationId) {
        OpenApiContext ctx = OpenApiContext.get();
        ResponseEntity<?> denied = check(ctx, workflowId, OpenApiScopes.WORKFLOWS_RUN);
        if (denied != null) {
            return denied;
        }
        if (!conversations.belongsToAgent(agentId(workflowId), conversationId)) {
            return error(HttpStatus.NOT_FOUND, "conversation_not_found", "会话不存在");
        }
        messageRepository.deleteByConversationId(conversationId);
        conversationRepository.deleteById(conversationId);
        audit.record("conversation.delete", "WORKFLOW", workflowId, "SUCCESS", null, "MEDIUM", conversationId);
        return ResponseEntity.ok(ApiResponse.ok("会话已删除", Map.of("id", conversationId)));
    }

    /** 凭证有这个权限、范围里有这个工作流、且凭证负责人有权用它；通过返回 null */
    private ResponseEntity<?> check(OpenApiContext ctx, String workflowId, String scope) {
        if (ctx == null || ctx.getKey() == null) {
            return error(HttpStatus.UNAUTHORIZED, "key_invalid", "未提供有效的开放凭证");
        }
        if (!ctx.hasScope(scope)) {
            audit.record("chat.denied", "WORKFLOW", workflowId, "DENIED", "scope_missing", "MEDIUM", scope);
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 " + scope + " 权限");
        }
        List<String> allowed = ctx.getKey().getWorkflowScope();
        WorkflowRecord record = workflows.findById(workflowId).orElse(null);
        CurrentActor actor = ctx.asActor();
        if (record == null || !allowed.isEmpty() && !allowed.contains(workflowId) || actor.isViewer()
                || !actor.isSuperAdmin() && !record.getOwnerId().equals(actor.getUserId())) {
            audit.record("chat.denied", "WORKFLOW", workflowId, "DENIED", "workflow_out_of_scope", "MEDIUM", null);
            return error(HttpStatus.FORBIDDEN, "workflow_out_of_scope", "工作流不存在，或不在当前凭证范围内");
        }
        return null;
    }

    private ResponseEntity<ApiResponse<Map<String, Object>>> error(HttpStatus status, String code, String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx != null) {
            data.put("request_id", ctx.getRequestId());
        }
        return ResponseEntity.status(status).body(ApiResponse.error(message, data));
    }
}
