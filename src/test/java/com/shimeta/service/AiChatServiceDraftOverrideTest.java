package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversation;
import com.shimeta.model.ChatMessage;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.ChatResponse;
import com.shimeta.model.LlmProtocolType;
import com.shimeta.model.LlmProvider;
import com.shimeta.model.LlmProviderType;
import com.shimeta.model.PromptVariable;
import com.shimeta.model.UserRole;
import com.shimeta.security.CurrentActor;
import com.shimeta.skill.SkillService;
import com.shimeta.skill.SkillSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class AiChatServiceDraftOverrideTest {

    private final AgentService agentService = mock(AgentService.class);
    private final AgentConversationService conversationService = mock(AgentConversationService.class);
    private final LlmGatewayService gatewayService = mock(LlmGatewayService.class);
    private final OpenAiCompatibleClient openAiClient = mock(OpenAiCompatibleClient.class);
    private final com.shimeta.tool.AgentToolRegistry toolRegistry = mock(com.shimeta.tool.AgentToolRegistry.class);
    private final KnowledgeBaseService knowledgeBaseService = mock(KnowledgeBaseService.class);
    private final ResourceAuthorizationService authService = mock(ResourceAuthorizationService.class);
    private final SkillService skillService = mock(SkillService.class);

    private Agent agent;
    private AiChatService service;

    @BeforeEach
    void setUp() {
        CurrentActor.clear();
        agent = new Agent();
        agent.setId("a1");
        agent.setName("测试助手");
        agent.setSystemPrompt("门店={{store_name}}");
        agent.setKnowledgeBaseIds(new ArrayList<>(List.of("kb-published")));
        agent.setKnowledgeMode(Agent.KNOWLEDGE_PRE_RETRIEVE);
        agent.setSkillIds(new ArrayList<>(List.of("skill-published")));
        agent.setMemoryTurns(0);
        agent.setMemoryCompression(false);
        agent.setPromptVariables(List.of());

        when(agentService.getById("a1")).thenReturn(Optional.of(agent));
        when(authService.canRunAgent(any(), any())).thenReturn(true);

        AgentConversation conv = new AgentConversation();
        conv.setId("conv-1");
        when(conversationService.appendTurn(any(), any(), any(), any(), any(), any(), anyLong(), anyInt(), any()))
                .thenReturn(conv);
        when(toolRegistry.getToolDefinitions(any())).thenReturn(List.of());

        LlmProvider provider = new LlmProvider();
        provider.setId("p1");
        provider.setName("主通道");
        provider.setVendor(LlmProviderType.CUSTOM);
        provider.setProtocol(LlmProtocolType.OPENAI);
        provider.setBaseUrl("https://example.test/v1");
        provider.setDefaultModel("test-model");
        provider.setSupportsTools(true);

        when(gatewayService.resolveRoute(any())).thenReturn(Optional.of(
                new LlmGatewayService.ResolvedRoute(provider, null, 30000, 0, "sk-test", null)));
        when(openAiClient.chatWithTools(anyString(), any(), anyString(), any(), anyBoolean(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new OpenAiCompatibleClient.ChatResult("OK", 10, 5, 15));

        service = new AiChatService(agentService, conversationService, gatewayService, openAiClient,
                mock(CustomHttpLlmClient.class), toolRegistry, mock(AgentToolSecretService.class),
                null, knowledgeBaseService, authService, null);
        service.setSkillService(skillService);
    }

    @AfterEach
    void tearDown() {
        CurrentActor.clear();
    }

    @Test
    @DisplayName("草稿覆盖知识库、检索方式、技能、变量与记忆轮数，且不修改持久化智能体")
    @SuppressWarnings("unchecked")
    void draftOverridesTakeEffectWithoutMutatingAgent() {
        CurrentActor actor = new CurrentActor("u1", "dev1", UserRole.DEVELOPER);
        CurrentActor.set(actor);

        when(skillService.validateBindings(eq(actor), eq(List.of("skill-draft")), eq(List.of("skill-published"))))
                .thenReturn(List.of("skill-draft"));
        when(skillService.runtimeSpecs(List.of("skill-draft")))
                .thenReturn(List.of(new SkillSpec("skill-draft", "草稿技能", "适用场景", "步骤正文", List.of())));
        when(knowledgeBaseService.searchableNames(List.of("kb-draft")))
                .thenReturn(Map.of("kb-draft", "草稿知识库"));

        PromptVariable draftVar = new PromptVariable();
        draftVar.setKey("store_name");
        draftVar.setLabel("门店");
        draftVar.setType("text");
        draftVar.setDefaultValue("深圳湾万象城");

        ChatRequest req = new ChatRequest();
        req.setAgentId("a1");
        req.setMessage("当前门店是哪里？");
        req.setKnowledgeBaseIdsDraft(List.of("kb-draft"));
        req.setKnowledgeModeDraft(Agent.KNOWLEDGE_AGENTIC);
        req.setSkillIdsDraft(List.of("skill-draft"));
        req.setPromptVariablesDraft(List.of(draftVar));
        req.setMemoryTurnsDraft(2);
        req.setHistory(List.of(
                new ChatMessage("user", "q1"), new ChatMessage("assistant", "a1"),
                new ChatMessage("user", "q2"), new ChatMessage("assistant", "a2"),
                new ChatMessage("user", "q3"), new ChatMessage("assistant", "a3")
        ));

        ChatResponse resp = service.chat(req);

        assertThat(resp.getReply()).isEqualTo("OK");
        // 校验草稿知识库权限（而非已发布依赖）
        verify(authService).checkRequestedKnowledgeBases(actor, List.of("kb-draft"));
        verify(authService, never()).checkAgentKnowledgeBaseDependencies(any());
        // 校验草稿技能
        verify(skillService).validateBindings(actor, List.of("skill-draft"), List.of("skill-published"));
        verify(skillService).runtimeSpecs(List.of("skill-draft"));
        // 模型自主检索草稿生效：请求 searchableNames 使用草稿 KB
        verify(knowledgeBaseService).searchableNames(List.of("kb-draft"));
        // 校验传给模型的消息：包含渲染后的草稿变量默认值 + 截断到最近 2 轮（4 条历史 + system + user = 6 条）
        ArgumentCaptor<List<Map<String, Object>>> messagesCaptor = ArgumentCaptor.forClass(List.class);
        verify(openAiClient).chatWithTools(anyString(), any(), anyString(), any(), anyBoolean(),
                messagesCaptor.capture(), any(), any(), any(), anyInt(), anyInt());
        List<Map<String, Object>> sent = messagesCaptor.getValue();
        assertThat(String.valueOf(sent.get(0).get("content"))).contains("门店=深圳湾万象城");
        assertThat(sent).hasSize(6); // system + 4 history messages (2 turns) + user

        // 已持久化的 agent 未被污染
        assertThat(agent.getKnowledgeBaseIds()).containsExactly("kb-published");
        assertThat(agent.getKnowledgeMode()).isEqualTo(Agent.KNOWLEDGE_PRE_RETRIEVE);
        assertThat(agent.getSkillIds()).containsExactly("skill-published");
        assertThat(agent.getMemoryTurns()).isZero();
        assertThat(agent.getPromptVariables()).isEmpty();
    }

    @Test
    @DisplayName("草稿清空知识库列表时跳过知识库依赖校验并不检索任何库")
    void emptyDraftKnowledgeBasesSkipsCheck() {
        ChatRequest req = new ChatRequest();
        req.setAgentId("a1");
        req.setMessage("你好");
        req.setKnowledgeBaseIdsDraft(List.of());

        ChatResponse resp = service.chat(req);

        assertThat(resp.getReply()).isEqualTo("OK");
        verify(authService, never()).checkAgentKnowledgeBaseDependencies(any());
        verify(authService, never()).checkRequestedKnowledgeBases(any(), any());
        verify(knowledgeBaseService, never()).buildRetrieval(any(), anyString(), anyInt());
    }
}
