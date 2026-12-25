package com.shimeta.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.ChatResponse;
import com.shimeta.security.CurrentActor;
import com.shimeta.trace.ChatTraceContext;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 调试页的流式对话：模型边生成边推送（message 事件），结束时推送 message_end（完整回复、模型、耗时、Token、工具调用）。
 * 与非流式接口走同一条对话链路（记忆、思考模式、工具、知识库、会话记录都一致）。
 */
@Service
public class AgentChatStreamService {

    private static final Logger log = LoggerFactory.getLogger(AgentChatStreamService.class);
    private static final long SSE_TIMEOUT_MS = 180_000L;

    private final AiChatService aiChatService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ExecutorService executor = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "debug-chat-stream");
        t.setDaemon(true);
        return t;
    });

    public AgentChatStreamService(AiChatService aiChatService) {
        this.aiChatService = aiChatService;
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    public SseEmitter stream(ChatRequest request, CurrentActor actor) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicBoolean closed = new AtomicBoolean(false);
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(() -> closed.set(true));
        emitter.onError(e -> closed.set(true));
        try {
            // 先推一行注释，让响应头立刻发出：模型排队时页面能确认已连上，而不是一直等响应头
            emitter.send(SseEmitter.event().comment("connected"));
        } catch (Exception ignored) {
            closed.set(true);
        }

        executor.execute(() -> {
            CurrentActor.set(actor);
            StreamingCitationStripper stripper = new StreamingCitationStripper();
            AtomicBoolean streamed = new AtomicBoolean(false);
            boolean enableTrace = !Boolean.FALSE.equals(request.getTraceEnabled());
            ChatTraceContext traceCtx = enableTrace
                    ? ChatTraceContext.begin(request.getAgentId(), null, step -> {
                        Map<String, Object> payload = new LinkedHashMap<>();
                        payload.put("traceId", ChatTraceContext.current() != null ? ChatTraceContext.current().getTraceId() : null);
                        payload.put("step", step);
                        send(emitter, closed, "trace_step", payload);
                    })
                    : null;
            try {
                ChatResponse response = aiChatService.chat(request, new AiChatService.StreamSink() {
                    @Override
                    public void onDelta(String text) {
                        streamed.set(true);
                        if (traceCtx != null) {
                            traceCtx.recordFirstToken();
                        }
                        sendAnswer(emitter, closed, stripper.push(text));
                    }

                    @Override
                    public boolean cancelled() {
                        return closed.get();
                    }
                });
                // 通道不支持流式或走了兜底回复时，拿到完整回复后一次性推送
                sendAnswer(emitter, closed, streamed.get() ? stripper.flush() : response.getReply());
                Map<String, Object> end = new LinkedHashMap<>();
                end.put("reply", response.getReply());
                end.put("model", response.getModel());
                end.put("latencyMs", response.getLatencyMs());
                end.put("tokensUsed", response.getTokensUsed());
                end.put("cachedPromptTokens", response.getCachedPromptTokens());
                end.put("toolCalled", response.getToolCalled());
                if (response.getNavigation() != null) end.put("navigation", response.getNavigation());
                end.put("skillsLoaded", response.getSkillsLoaded());
                end.put("knowledgeSearches", response.getKnowledgeSearches());
                end.put("images", response.getImages());
                end.put("videos", response.getVideos());
                end.put("attachments", response.getAttachments());
                end.put("failoverFrom", response.getFailoverFrom());
                end.put("channel", response.getChannel());
                end.put("routeNotice", response.getRouteNotice());
                end.put("conversationId", response.getConversationId());
                end.put("degraded", Boolean.TRUE.equals(response.getDegraded()));
                end.put("source", response.getSource());
                if (response.getFaqId() != null) {
                    end.put("faqId", response.getFaqId());
                    end.put("faqMatch", response.getFaqMatch());
                    end.put("faqSimilarity", response.getFaqSimilarity());
                }
                if (response.getTrace() != null) {
                    end.put("trace", response.getTrace());
                }
                send(emitter, closed, "message_end", end);
                complete(emitter);
            } catch (IllegalStateException | IllegalArgumentException e) {
                String msg = e.getMessage() == null ? "对话失败" : e.getMessage();
                Map<String, Object> errPayload = new LinkedHashMap<>();
                errPayload.put("message", msg);
                if (traceCtx != null) {
                    errPayload.put("trace", traceCtx.snapshotError(msg));
                }
                send(emitter, closed, "error", errPayload);
                complete(emitter);
            } catch (Exception e) {
                log.error("调试页流式对话失败: {}", e.getMessage(), e);
                String msg = "当前无法完成模型调用，请检查模型网关配置或稍后重试";
                Map<String, Object> errPayload = new LinkedHashMap<>();
                errPayload.put("message", msg);
                if (traceCtx != null) {
                    errPayload.put("trace", traceCtx.snapshotError(e.getMessage() != null ? e.getMessage() : msg));
                }
                send(emitter, closed, "error", errPayload);
                complete(emitter);
            } finally {
                if (traceCtx != null) {
                    ChatTraceContext.clear();
                }
                CurrentActor.clear();
            }
        });
        return emitter;
    }

    /** 连接已超时或断开时 Tomcat 已回收响应，再 complete 会抛异常，忽略即可 */
    private void complete(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // 连接已关闭
        }
    }

    private void sendAnswer(SseEmitter emitter, AtomicBoolean closed, String text) {
        if (text != null && !text.isEmpty()) {
            send(emitter, closed, "message", Map.of("answer", text));
        }
    }

    private void send(SseEmitter emitter, AtomicBoolean closed, String event, Map<String, Object> payload) {
        if (closed.get()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name(event).data(objectMapper.writeValueAsString(payload)));
        } catch (Exception e) {
            // 页面已关闭或切换：停止推送，并通过 cancelled() 让模型停止生成
            closed.set(true);
        }
    }
}
