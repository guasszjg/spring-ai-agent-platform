package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversation;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.LlmProtocolType;
import com.shimeta.model.LlmProvider;
import com.shimeta.model.LlmProviderType;
import com.shimeta.service.tool.ToolRoutingService;
import com.shimeta.tool.AgentToolRegistry;
import com.shimeta.trace.ChatTraceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 动态工具加载接入对话：发给模型的 tools、系统提示里的工具指引、执行白名单都来自同一份加载结果；
 * 全量加载与以前一样；智能加载在小窗口下不再因无关工具跳过知识库检索；向量服务出错不影响问答。
 */
class AiChatServiceToolLoadingTest {

    private final AgentService agentService = mock(AgentService.class);
    private final AgentConversationService conversationService = mock(AgentConversationService.class);
    private final LlmGatewayService gatewayService = mock(LlmGatewayService.class);
    private final OpenAiCompatibleClient openAiClient = mock(OpenAiCompatibleClient.class);
    private final KnowledgeBaseService knowledgeBaseService = mock(KnowledgeBaseService.class);
    private final AgentToolRegistry toolRegistry = mock(AgentToolRegistry.class);
    private final LlmProvider primary = new LlmProvider();
    private final Agent agent = new Agent();
    private com.shimeta.service.tool.ToolRoutingServiceTestAccess.Fake vectors;
    private AiChatService service;

    private static final String LONG = "。参数说明：".repeat(40);

    static Map<String, Object> tool(String name, String desc) {
        return Map.of("type", "function", "function", Map.of("name", name, "description", desc + LONG,
                "parameters", Map.of("type", "object", "properties", Map.of())));
    }

    @BeforeEach
    void setUp() {
        com.shimeta.security.CurrentActor.clear();
        primary.setId("p1");
        primary.setName("板卡小模型");
        primary.setVendor(LlmProviderType.CUSTOM);
        primary.setProtocol(LlmProtocolType.OPENAI);
        primary.setBaseUrl("http://model");
        primary.setDefaultModel("small");
        agent.setId("a1");
        agent.setName("导购");
        agent.setKnowledgeBaseIds(List.of("kb1"));
        agent.setMemoryTurns(0);
        when(agentService.getById("a1")).thenReturn(Optional.of(agent));
        when(knowledgeBaseService.buildRetrieval(any(), any()))
                .thenReturn(new KnowledgeBaseService.RetrievalContext("【资料】默认", List.of()));
        when(knowledgeBaseService.buildRetrieval(any(), any(), any()))
                .thenReturn(new KnowledgeBaseService.RetrievalContext("【资料】按预算", List.of()));
        when(gatewayService.resolveRoute(any())).thenReturn(Optional.of(
                new LlmGatewayService.ResolvedRoute(primary, null, 1000, 0, "k1", null)));
        List<Map<String, Object>> defs = List.of(
                tool("mall_navigate", "为用户规划去某个店铺或地点的路线，返回导航地图"),
                tool("mall_select", "在上一轮给出的多个候选地点中选择第几个"),
                tool("mall_step", "路线导航中的下一步指引"),
                tool("mall_set_profile", "设置出行方式，如轮椅无障碍路线"),
                tool("time_get_current_time", "获取当前日期和时间"));
        when(toolRegistry.getToolDefinitions(any())).thenReturn(defs);
        AgentConversation conversation = new AgentConversation();
        conversation.setId("c1");
        when(conversationService.appendTurn(any(), any(), any(), any(), any(), any(), anyLong(), anyInt(), any()))
                .thenReturn(conversation);
        when(openAiClient.chatWithTools(anyString(), any(), anyString(), any(), anyBoolean(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new OpenAiCompatibleClient.ChatResult("好的", 10, 2, 12));
        service = new AiChatService(agentService, conversationService, gatewayService, openAiClient,
                mock(CustomHttpLlmClient.class), toolRegistry, mock(AgentToolSecretService.class),
                null, knowledgeBaseService, mock(ResourceAuthorizationService.class), null);
        vectors = new com.shimeta.service.tool.ToolRoutingServiceTestAccess.Fake();
        service.setToolRoutingService(new ToolRoutingService(vectors));
    }

    @AfterEach
    void tearDown() {
        ChatTraceContext.clear();
    }

    static final String AUTO = "{\"mode\":\"AUTO\",\"maxDynamic\":2,\"minScore\":0.3,\"margin\":0.05,"
            + "\"examples\":{\"mall_navigate\":[\"路易威登怎么走\",\"带我去电影院\"],\"time_get_current_time\":[\"现在几点\"]}}";

    private ChatRequest request(String msg) {
        ChatRequest request = new ChatRequest();
        request.setAgentId("a1");
        request.setMessage(msg);
        request.setEnabledTools(List.of("mall_navigate", "mall_select", "mall_step", "mall_set_profile", "time_get_current_time"));
        return request;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> sentTools() {
        ArgumentCaptor<List<Map<String, Object>>> tools = ArgumentCaptor.forClass(List.class);
        verify(openAiClient).chatWithTools(anyString(), any(), anyString(), any(), anyBoolean(),
                any(), tools.capture(), any(), any(), anyInt(), anyInt());
        return tools.getValue();
    }

    @SuppressWarnings("unchecked")
    private Set<String> allowed() {
        ArgumentCaptor<Collection<String>> c = ArgumentCaptor.forClass(Collection.class);
        verify(toolRegistry, atLeastOnce()).setAllowedFunctions(c.capture());
        return Set.copyOf(c.getValue());
    }

    private static List<String> names(List<Map<String, Object>> tools) {
        List<String> out = new ArrayList<>();
        tools.forEach(t -> out.add(com.shimeta.service.tool.ToolLoadPlan.nameOf(t)));
        return out;
    }

    @Test
    void allModeSendsEverythingAndWhitelistsIt() {
        service.chat(request("会员积分规则是怎样的"));
        assertThat(sentTools()).hasSize(5);
        assertThat(allowed()).hasSize(5);
        assertThat(vectors.calls()).isZero();
    }

    @Test
    void autoModeSendsZeroToolsForPlainQuestion() {
        agent.setToolLoading(AUTO);
        service.chat(request("会员积分规则是怎样的"));
        assertThat(sentTools()).isEmpty();
        assertThat(allowed()).isEmpty();
        assertThat(vectors.calls()).isEqualTo(1);
    }

    @Test
    void autoModeSendsOnlyNavigationAndPromptMatches() {
        agent.setToolLoading(AUTO);
        service.chat(request("路易威登怎么走"));
        assertThat(names(sentTools())).contains("mall_navigate").doesNotContain("time_get_current_time");
        assertThat(allowed()).isEqualTo(Set.copyOf(names(sentTools())));
    }

    @Test
    void smallWindowNoLongerSkipsRetrievalInAutoMode() {
        primary.setContextWindow(2048);
        agent.setToolLoading(AUTO);
        ChatTraceContext.begin("a1", null, null);
        service.chat(request("推荐一家火锅店"));
        verify(knowledgeBaseService).buildRetrieval(any(), any(), any());
    }

    @Test
    void smallWindowAllModeSkipsRetrievalAndWarnsAgainstMakingUpFacts() {
        primary.setContextWindow(2048);
        service.chat(request("推荐一家火锅店"));
        verify(knowledgeBaseService, never()).buildRetrieval(any(), any(), any());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> messages = ArgumentCaptor.forClass(List.class);
        verify(openAiClient).chatWithTools(anyString(), any(), anyString(), any(), anyBoolean(),
                messages.capture(), any(), any(), any(), anyInt(), anyInt());
        assertThat(String.valueOf(messages.getValue())).contains(AiChatService.SKIPPED_RETRIEVAL_NOTICE);
    }

    @Test
    void vectorFailureStillAnswers() {
        agent.setToolLoading(AUTO);
        vectors.fail(new IllegalStateException("connect timed out"));
        var resp = service.chat(request("路易威登怎么走"));
        assertThat(resp.getReply()).isEqualTo("好的");
        assertThat(sentTools()).isEmpty();
    }

    @Test
    void draftOnlyHonoredForEditors() {
        // 没有登录身份（开放接口、分享链接走这里时不会带草稿；就算带了也不认）
        ChatRequest r = request("会员积分规则是怎样的");
        r.setToolLoadingDraft(AUTO);
        service.chat(r);
        assertThat(sentTools()).hasSize(5);
    }
}
