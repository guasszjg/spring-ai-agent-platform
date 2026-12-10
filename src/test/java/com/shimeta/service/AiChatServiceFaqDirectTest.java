package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversation;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.ChatResponse;
import com.shimeta.model.KnowledgeFaq;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 对话流程里的 FAQ 优先直答：命中不调模型；没打开、不查知识库、传了提示词且设置跳过时走正常流程 */
class AiChatServiceFaqDirectTest {

    private final AgentService agentService = mock(AgentService.class);
    private final AgentConversationService conversationService = mock(AgentConversationService.class);
    private final LlmGatewayService gatewayService = mock(LlmGatewayService.class);
    private final OpenAiCompatibleClient openAiClient = mock(OpenAiCompatibleClient.class);
    private final FaqDirectAnswerService faqDirect = mock(FaqDirectAnswerService.class);
    private final com.shimeta.tool.AgentToolRegistry toolRegistry = mock(com.shimeta.tool.AgentToolRegistry.class);
    private final Agent agent = new Agent();
    private AiChatService service;
    private KnowledgeFaq faq;

    @BeforeEach
    void setUp() {
        com.shimeta.security.CurrentActor.clear();
        agent.setId("a1");
        agent.setName("导购");
        agent.setKnowledgeBaseIds(List.of("kb1"));
        agent.setFaqDirectAnswer(true);
        when(agentService.getById("a1")).thenReturn(Optional.of(agent));
        AgentConversation conversation = new AgentConversation();
        conversation.setId("c1");
        when(conversationService.appendTurn(any(), any(), any(), any(), any(), any(), anyLong(), anyInt(), any()))
                .thenReturn(conversation);
        when(toolRegistry.getToolDefinitions(any())).thenReturn(List.of());
        faq = new KnowledgeFaq();
        faq.setId("f1");
        faq.setQuestion("三丽鸥在哪？");
        faq.setAnswer("D区B1，铺位号 DB135。");
        service = new AiChatService(agentService, conversationService, gatewayService, openAiClient,
                mock(CustomHttpLlmClient.class), toolRegistry, mock(AgentToolSecretService.class),
                null, mock(KnowledgeBaseService.class), mock(ResourceAuthorizationService.class), null);
        service.setFaqDirectAnswerService(faqDirect);
    }

    private void hit() {
        when(faqDirect.match(any(), anyString(), anyDouble())).thenReturn(new FaqDirectAnswerService.Outcome(
                new FaqDirectAnswerService.Match(faq, "vector", 0.95, 0.4, List.of("/uploads/knowledge/a.png"), List.of()),
                "相似度 0.95", 0.95, faq.getQuestion(), 3));
    }

    private ChatRequest request() {
        ChatRequest r = new ChatRequest();
        r.setAgentId("a1");
        r.setMessage("三丽鸥的店在什么位置");
        r.setAccount("dev");
        return r;
    }

    @Test
    @DisplayName("命中：返回 FAQ 标准答案和附图，不调用模型，写入会话，流式一次推送")
    void hitReturnsFaqAnswer() {
        hit();
        List<String> streamed = new ArrayList<>();
        ChatResponse resp = service.chat(request(), new AiChatService.StreamSink() {
            @Override
            public void onDelta(String text) {
                streamed.add(text);
            }

            @Override
            public boolean cancelled() {
                return false;
            }
        });
        assertThat(resp.getReply()).isEqualTo("D区B1，铺位号 DB135。");
        assertThat(resp.getSource()).isEqualTo("FAQ");
        assertThat(resp.getFaqId()).isEqualTo("f1");
        assertThat(resp.getModel()).isEqualTo(AiChatService.FAQ_DIRECT_MODEL);
        assertThat(resp.getImages()).containsExactly("/uploads/knowledge/a.png");
        assertThat(resp.getTokensUsed()).isZero();
        assertThat(resp.getConversationId()).isEqualTo("c1");
        assertThat(streamed).containsExactly("D区B1，铺位号 DB135。");
        verify(faqDirect).match(eq(List.of("kb1")), eq("三丽鸥的店在什么位置"), eq(0.92));
        verifyNoInteractions(gatewayService, openAiClient);
        verify(conversationService).appendTurn(eq("a1"), any(), eq("dev"), eq("三丽鸥的店在什么位置"),
                eq("D区B1，铺位号 DB135。"), eq(AiChatService.FAQ_DIRECT_MODEL), anyLong(), eq(0), any());
        verify(agentService).recordInvocation(eq("a1"), anyLong(), eq(0L), eq(0L), eq(true), eq(false), eq(0L));
    }

    @Test
    @DisplayName("没打开开关、本轮不查知识库、传了提示词且设置跳过：都不做 FAQ 匹配")
    void skippedCases() {
        hit();
        agent.setFaqDirectAnswer(false);
        callIgnoringModelFailure(request());

        agent.setFaqDirectAnswer(true);
        ChatRequest noKb = request();
        noKb.setKnowledgeBaseOverride(List.of());
        callIgnoringModelFailure(noKb);

        agent.setFaqDirectSkipOnPrompt(true);
        ChatRequest prompted = request();
        prompted.setPromptOverridden(true);
        callIgnoringModelFailure(prompted);

        verify(faqDirect, never()).match(any(), anyString(), anyDouble());
    }

    @Test
    @DisplayName("传了提示词但没设置跳过：仍然直答（默认）；门槛按智能体设置")
    void promptOverriddenStillAnswersByDefault() {
        hit();
        agent.setFaqDirectThreshold(0.88);
        ChatRequest prompted = request();
        prompted.setPromptOverridden(true);
        assertThat(service.chat(prompted).getSource()).isEqualTo("FAQ");
        verify(faqDirect).match(any(), anyString(), eq(0.88));
    }

    @Test
    @DisplayName("没命中且设置了固定回答：返回固定回答，不调用模型；没填内容用默认话术")
    void missWithFixedReply() {
        agent.setFaqDirectMissMode("FIXED");
        agent.setFaqDirectMissReply("请到 A 区一楼服务台咨询。");
        when(faqDirect.match(any(), anyString(), anyDouble()))
                .thenReturn(new FaqDirectAnswerService.Outcome(null, "低于门槛", 0.7, "三丽鸥在哪？", 3));
        List<String> streamed = new ArrayList<>();
        ChatResponse resp = service.chat(request(), new AiChatService.StreamSink() {
            @Override
            public void onDelta(String text) {
                streamed.add(text);
            }

            @Override
            public boolean cancelled() {
                return false;
            }
        });
        assertThat(resp.getReply()).isEqualTo("请到 A 区一楼服务台咨询。");
        assertThat(resp.getSource()).isEqualTo("FAQ_MISS");
        assertThat(resp.getModel()).isEqualTo(AiChatService.FAQ_MISS_MODEL);
        assertThat(resp.getFaqId()).isNull();
        assertThat(resp.getImages()).isEmpty();
        assertThat(streamed).containsExactly("请到 A 区一楼服务台咨询。");
        verifyNoInteractions(gatewayService, openAiClient);

        agent.setFaqDirectMissReply(null);
        assertThat(service.chat(request()).getReply()).isEqualTo(Agent.DEFAULT_FAQ_MISS_REPLY);
    }

    @Test
    @DisplayName("调试草稿优先：已发布关闭、草稿打开时直答且用草稿门槛；已发布打开、草稿关闭时不匹配")
    void draftOverridesPublished() {
        hit();
        agent.setFaqDirectAnswer(false);
        com.shimeta.model.FaqDirectSettings draft = new com.shimeta.model.FaqDirectSettings();
        draft.setFaqDirectAnswer(true);
        draft.setFaqDirectThreshold(0.85);
        ChatRequest withDraft = request();
        withDraft.setFaqDirectDraft(draft);
        assertThat(service.chat(withDraft).getSource()).isEqualTo("FAQ");
        verify(faqDirect).match(any(), anyString(), eq(0.85));

        // 没带草稿（线上）：按已发布的「关闭」，不做匹配
        reset(faqDirect);
        callIgnoringModelFailure(request());
        verify(faqDirect, never()).match(any(), anyString(), anyDouble());

        // 已发布打开、草稿关闭：调试里不直答
        agent.setFaqDirectAnswer(true);
        com.shimeta.model.FaqDirectSettings off = new com.shimeta.model.FaqDirectSettings();
        off.setFaqDirectAnswer(false);
        ChatRequest draftOff = request();
        draftOff.setFaqDirectDraft(off);
        callIgnoringModelFailure(draftOff);
        verify(faqDirect, never()).match(any(), anyString(), anyDouble());
    }

    @Test
    @DisplayName("草稿里的「没命中固定回答」只在调试生效")
    void draftMissReply() {
        when(faqDirect.match(any(), anyString(), anyDouble()))
                .thenReturn(new FaqDirectAnswerService.Outcome(null, "低于门槛", 0.7, "三丽鸥在哪？", 3));
        com.shimeta.model.FaqDirectSettings draft = new com.shimeta.model.FaqDirectSettings();
        draft.setFaqDirectMissMode("FIXED");
        draft.setFaqDirectMissReply("草稿话术");
        ChatRequest withDraft = request();
        withDraft.setFaqDirectDraft(draft);
        assertThat(service.chat(withDraft).getReply()).isEqualTo("草稿话术");

        // 线上没有草稿，已发布是「交给模型」
        callIgnoringModelFailure(request());
        verify(gatewayService, atLeastOnce()).resolveRoute(any());
    }

    @Test
    @DisplayName("设置了固定回答，但没能完整匹配（如向量调用失败）：仍交给模型，不用固定回答挡掉")
    void technicalMissFallsBackEvenWithFixedReply() {
        agent.setFaqDirectMissMode("FIXED");
        when(faqDirect.match(any(), anyString(), anyDouble()))
                .thenReturn(new FaqDirectAnswerService.Outcome(null, "向量匹配失败：timeout", null, null, 3, true));
        callIgnoringModelFailure(request());
        verify(gatewayService, atLeastOnce()).resolveRoute(any());
        verify(conversationService, never()).appendTurn(any(), any(), any(), any(), eq(Agent.DEFAULT_FAQ_MISS_REPLY),
                any(), anyLong(), anyInt(), any());
    }

    @Test
    @DisplayName("未命中或匹配出错：走正常的模型流程")
    void missFallsThrough() {
        when(faqDirect.match(any(), anyString(), anyDouble()))
                .thenReturn(new FaqDirectAnswerService.Outcome(null, "低于门槛", 0.7, "三丽鸥在哪？", 3));
        callIgnoringModelFailure(request());
        verify(gatewayService, atLeastOnce()).resolveRoute(any());

        reset(faqDirect);
        when(faqDirect.match(any(), anyString(), anyDouble())).thenThrow(new IllegalStateException("boom"));
        callIgnoringModelFailure(request());
        verify(gatewayService, atLeast(2)).resolveRoute(any());
    }

    /** 测试里没有配置模型通道，正常流程会以「没有可用通道」结束；这里只关心有没有走到模型这一步 */
    private void callIgnoringModelFailure(ChatRequest r) {
        try {
            service.chat(r);
        } catch (RuntimeException ignored) {
            // 预期：没有模型通道
        }
    }
}
