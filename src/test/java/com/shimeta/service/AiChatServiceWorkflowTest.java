package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversation;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.LlmProtocolType;
import com.shimeta.model.LlmProvider;
import com.shimeta.model.LlmProviderType;
import com.shimeta.workflow.WorkflowRecord;
import com.shimeta.workflow.WorkflowRecordRepository;
import com.shimeta.workflow.WorkflowExecutor;
import com.shimeta.workflow.WorkflowService;
import com.shimeta.workflow.WorkflowValidator;
import com.shimeta.workflow.WorkflowVersion;
import com.shimeta.workflow.WorkflowVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 工作流智能体走会员问答模板：FAQ 命中不调模型；没命中检索后只按资料回答；查不到、出错走固定回复 */
class AiChatServiceWorkflowTest {

    private final AgentService agentService = mock(AgentService.class);
    private final AgentConversationService conversationService = mock(AgentConversationService.class);
    private final LlmGatewayService gatewayService = mock(LlmGatewayService.class);
    private final OpenAiCompatibleClient openAiClient = mock(OpenAiCompatibleClient.class);
    private final KnowledgeBaseService knowledgeBaseService = mock(KnowledgeBaseService.class);
    private final FaqDirectAnswerService faqService = mock(FaqDirectAnswerService.class);
    private final Agent agent = new Agent();
    private AiChatService service;
    private WorkflowChatService runtime;

    @BeforeEach
    void setUp() throws Exception {
        com.shimeta.security.CurrentActor.clear();
        LlmProvider primary = new LlmProvider();
        primary.setId("p1");
        primary.setName("通道");
        primary.setVendor(LlmProviderType.CUSTOM);
        primary.setProtocol(LlmProtocolType.OPENAI);
        primary.setBaseUrl("http://model");
        primary.setDefaultModel("small");
        primary.setContextWindow(2048);
        agent.setId("a1");
        agent.setName("会员助手");
        agent.setSystemPrompt("你是商场客服。");
        agent.setKnowledgeBaseIds(List.of("kb1"));
        when(agentService.getById("a1")).thenReturn(Optional.of(agent));
        when(gatewayService.resolveRoute(any())).thenReturn(Optional.of(
                new LlmGatewayService.ResolvedRoute(primary, null, 1000, 0, "k1", null)));
        AgentConversation conversation = new AgentConversation();
        conversation.setId("c1");
        when(conversationService.appendTurn(any(), any(), any(), any(), any(), any(), anyLong(), anyInt(), any()))
                .thenReturn(conversation);
        when(openAiClient.chatWithTools(anyString(), any(), anyString(), any(), anyBoolean(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new OpenAiCompatibleClient.ChatResult("按资料回答", 100, 5, 105));

        service = new AiChatService(agentService, conversationService, gatewayService, openAiClient,
                mock(CustomHttpLlmClient.class), mock(com.shimeta.tool.AgentToolRegistry.class),
                mock(AgentToolSecretService.class), null, knowledgeBaseService, mock(ResourceAuthorizationService.class), null);

        // 用 WorkflowService 里同一份会员模板
        var member = WorkflowService.class.getDeclaredMethod("member");
        member.setAccessible(true);
        WorkflowService templates = new WorkflowService(null, null, null, null, null, null);
        String definition = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(member.invoke(templates))
                .replace("\"knowledgeBaseIds\":[]", "\"knowledgeBaseIds\":[\"kb1\"]");
        WorkflowRecord record = new WorkflowRecord();
        record.setId("w1");
        record.setOwnerId("u1");
        record.setName("流程");
        record.release("v1", WorkflowRecord.ONLINE);
        WorkflowRecordRepository workflows = mock(WorkflowRecordRepository.class);
        when(workflows.findById("w1")).thenReturn(Optional.of(record));
        WorkflowVersionRepository versions = mock(WorkflowVersionRepository.class);
        when(versions.findById("v1")).thenReturn(Optional.of(new WorkflowVersion("v1", "w1", 1, definition, 1, null, "u1")));
        var users = mock(com.shimeta.repository.UserRepository.class);
        var owner = new com.shimeta.model.AppUser();
        owner.setId("u1");
        owner.setUsername("alice");
        owner.setRole("DEVELOPER");
        when(users.findById("u1")).thenReturn(Optional.of(owner));
        runtime = new WorkflowChatService(versions, new WorkflowExecutor(new WorkflowValidator()), faqService,
                knowledgeBaseService, service);
        runtime.setResources(mock(com.shimeta.workflow.WorkflowResources.class), workflows, users);
    }

    /** 不借智能体：节点自己选知识库；没权限或没选时走「出错」 */
    @Test
    void standaloneRunUsesNodeKnowledgeAndChecksPermission() throws Exception {
        var member = WorkflowService.class.getDeclaredMethod("member");
        member.setAccessible(true);
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(member.invoke(
                new WorkflowService(null, null, null, null, null, null)));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var picked = mapper.readValue(json.replace("\"knowledgeBaseIds\":[]", "\"knowledgeBaseIds\":[\"kb9\"]"),
                com.shimeta.workflow.WorkflowDefinition.class);
        var blank = mapper.readValue(json, com.shimeta.workflow.WorkflowDefinition.class);
        var resources = mock(com.shimeta.workflow.WorkflowResources.class);
        WorkflowChatService runtime = new WorkflowChatService(mock(WorkflowVersionRepository.class),
                new WorkflowExecutor(new WorkflowValidator()), faqService, knowledgeBaseService, service);
        runtime.setResources(resources, null, null);
        var actor = new com.shimeta.security.CurrentActor("u1", "alice", com.shimeta.model.UserRole.DEVELOPER);
        miss();
        evidence("营业时间 10 点到 22 点");

        var result = runtime.debug(actor, "w1", picked, "几点开门", java.util.Map.of(), false, null);
        assertThat(result.reply()).isEqualTo("按资料回答");
        verify(faqService).match(org.mockito.ArgumentMatchers.eq(List.of("kb9")), any(), anyDouble());
        verify(resources, org.mockito.Mockito.atLeastOnce()).requireKnowledgeBases(actor, List.of("kb9"));
        verify(conversationService, never()).appendTurn(any(), any(), any(), any(), any(), any(), anyLong(), anyInt(), any());

        org.mockito.Mockito.doThrow(new IllegalStateException("无权使用")).when(resources)
                .requireKnowledgeBases(any(), any());
        var denied = runtime.debug(actor, "w1", picked, "几点开门", java.util.Map.of(), false, null);
        assertThat(denied.reply()).isEqualTo("服务暂时不可用，请稍后再试。");
        assertThat(denied.path()).anyMatch(s -> "error".equals(s.port()) && s.detail().contains("无权使用"));

        var empty = runtime.debug(actor, "w1", blank, "几点开门", java.util.Map.of(), false, null);
        assertThat(empty.path()).anyMatch(s -> "error".equals(s.port()) && s.detail().contains("还没选知识库"));
    }

    private ChatRequest request(String message) {
        ChatRequest request = new ChatRequest();
        request.setAgentId("a1");
        request.setMessage(message);
        return request;
    }

    private void miss() {
        when(faqService.match(any(), any(), anyDouble()))
                .thenReturn(new FaqDirectAnswerService.Outcome(null, "没有足够像的问题", 0.3, null, 1));
    }

    private void evidence(String text) {
        when(knowledgeBaseService.buildRetrieval(any(), any()))
                .thenReturn(new KnowledgeBaseService.RetrievalContext(text, List.of(), List.of(), List.of(), false));
    }

    private void verifyNoModelCall() {
        verify(openAiClient, never()).chatWithTools(anyString(), any(), anyString(), any(), anyBoolean(), any(), any(),
                any(), any(), anyInt(), anyInt());
    }

    @Test
    void faqHitReturnsStandardAnswerWithoutModel() {
        KnowledgeFaq faq = mock(KnowledgeFaq.class);
        when(faq.getId()).thenReturn("f1");
        when(faq.getQuestion()).thenReturn("消费1元积几分");
        when(faq.getAnswer()).thenReturn("积1分。餐饮和超市除外。");
        FaqDirectAnswerService.Match match = mock(FaqDirectAnswerService.Match.class);
        when(match.faq()).thenReturn(faq);
        when(match.images()).thenReturn(List.of("/a.png"));
        when(match.videos()).thenReturn(List.of());
        FaqDirectAnswerService.Outcome outcome = mock(FaqDirectAnswerService.Outcome.class);
        when(outcome.hit()).thenReturn(true);
        when(outcome.match()).thenReturn(match);
        when(faqService.match(any(), any(), anyDouble())).thenReturn(outcome);

        var response = runtime.run("w1", request("消费1元积几分？"), null).result();

        assertThat(response.reply()).isEqualTo("积1分。餐饮和超市除外。");
        assertThat(response.images()).containsExactly("/a.png");
        assertThat(response.faqId()).isEqualTo("f1");
        assertThat(response.promptTokens()).isZero();
        verifyNoModelCall();
        verify(knowledgeBaseService, never()).buildRetrieval(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void missRetrievesAndAnswersOnlyFromEvidence() {
        miss();
        evidence("停车前2小时免费。".repeat(400));

        var response = runtime.run("w1", request("停车怎么收费"), null).result();

        assertThat(response.reply()).isEqualTo("按资料回答");
        assertThat(response.promptTokens()).isEqualTo(100);
        assertThat(response.completionTokens()).isEqualTo(5);
        ArgumentCaptor<List<Map<String, Object>>> messages = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<Map<String, Object>>> tools = ArgumentCaptor.forClass(List.class);
        verify(openAiClient).chatWithTools(anyString(), any(), anyString(), any(), anyBoolean(), messages.capture(),
                tools.capture(), any(), any(), anyInt(), anyInt());
        assertThat(tools.getValue()).isEmpty();
        String system = String.valueOf(messages.getValue().get(0).get("content"));
        String user = String.valueOf(messages.getValue().get(messages.getValue().size() - 1).get("content"));
        // 新模板不再继承智能体提示词
        assertThat(system).contains("回答要简短、直接。", "只根据用户消息里的资料回答");
        assertThat(user).contains("停车前2小时免费", "停车怎么收费");
        // 资料超出窗口时截短
        assertThat(AiChatService.estimateTokens(system + user)).isLessThan(2048);
    }

    @Test
    void noEvidenceAndFailuresUseFixedReplies() {
        miss();
        when(knowledgeBaseService.buildRetrieval(any(), any()))
                .thenReturn(new KnowledgeBaseService.RetrievalContext("", List.of(), List.of(), List.of(), true));
        assertThat(runtime.run("w1", request("有没有空中花园"), null).result().reply()).contains("暂时无法确认");
        verifyNoModelCall();

        when(faqService.match(any(), any(), anyDouble())).thenThrow(new IllegalStateException("向量服务超时"));
        assertThat(runtime.run("w1", request("停车怎么收费"), null).result().reply()).contains("服务暂时不可用");
    }

    @Test
    void streamsModelTextAndReportsVersion() {
        miss();
        evidence("资料");
        when(openAiClient.chatWithToolsStreaming(anyString(), any(), anyString(), any(), anyBoolean(), any(), any(), any(),
                any(), anyInt(), any(), any(), anyInt())).thenAnswer(i -> {
            java.util.function.Consumer<String> out = i.getArgument(10);
            out.accept("前两小时");
            out.accept("免费");
            return new OpenAiCompatibleClient.ChatResult("前两小时免费", 10, 4, 14);
        });
        List<String> pushed = new ArrayList<>();
        var run = runtime.run("w1", request("停车怎么收费"), new AiChatService.StreamSink() {
            @Override
            public void onDelta(String text) {
                pushed.add(text);
            }

            @Override
            public boolean cancelled() {
                return false;
            }
        });
        assertThat(pushed).containsExactly("前两小时", "免费");
        assertThat(run.result().reply()).isEqualTo("前两小时免费");
        assertThat(run.version()).isEqualTo(1);
        assertThat(run.conversationId()).isNotBlank();

        assertThatThrownBy(() -> runtime.run("missing", request("你好"), null)).hasMessageContaining("不存在");
    }
}