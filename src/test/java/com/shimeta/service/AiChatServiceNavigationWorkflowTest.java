package com.shimeta.service;

import com.shimeta.mcp.NavigationTurnTestAccess;
import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversation;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.LlmProtocolType;
import com.shimeta.model.LlmProvider;
import com.shimeta.model.LlmProviderType;
import com.shimeta.tool.AgentToolRegistry;
import com.shimeta.workflow.WorkflowRecord;
import com.shimeta.workflow.WorkflowRecordRepository;
import com.shimeta.workflow.WorkflowExecutor;
import com.shimeta.workflow.WorkflowService;
import com.shimeta.workflow.WorkflowValidator;
import com.shimeta.workflow.WorkflowVersion;
import com.shimeta.workflow.WorkflowVersionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 问路与咨询模板：平台直接调用问路工具（不靠模型工具调用），候选续选按会话隔离，失败不发地图 */
class AiChatServiceNavigationWorkflowTest {

    private static final String GO = "mcp_d01__mall_navigate";
    private static final String SELECT = "mcp_d01__mall_select";
    private static final String BASE = "http://map";

    private final AgentService agentService = mock(AgentService.class);
    private final AgentConversationService conversationService = mock(AgentConversationService.class);
    private final LlmGatewayService gatewayService = mock(LlmGatewayService.class);
    private final OpenAiCompatibleClient openAiClient = mock(OpenAiCompatibleClient.class);
    private final AgentToolRegistry registry = mock(AgentToolRegistry.class);
    private final Agent agent = new Agent();
    private final List<String> calls = new ArrayList<>();
    private String intent = "nav";
    private Map<String, Object> navResult;
    private AiChatService service;
    private WorkflowChatService runtime;

    private static Map<String, Object> def(String name) {
        return Map.of("type", "function", "function", Map.of("name", name, "parameters",
                Map.of("type", "object", "properties", Map.of("index", Map.of("type", "integer"), "text", Map.of("type", "string")))));
    }

    @BeforeEach
    void setUp() throws Exception {
        com.shimeta.security.CurrentActor.clear();
        LlmProvider primary = new LlmProvider();
        primary.setId("p1");
        primary.setName("8B");
        primary.setVendor(LlmProviderType.CUSTOM);
        primary.setProtocol(LlmProtocolType.OPENAI);
        primary.setBaseUrl("http://model");
        primary.setDefaultModel("small");
        primary.setSupportsTools(false);
        agent.setId("a1");
        agent.setName("问路屏");
        agent.setToolsConfig("[{\"name\":\"" + GO + "\",\"enabled\":true},{\"name\":\"" + SELECT + "\",\"enabled\":true}]");
        when(agentService.getById("a1")).thenReturn(Optional.of(agent));
        when(gatewayService.resolveRoute(any())).thenReturn(Optional.of(
                new LlmGatewayService.ResolvedRoute(primary, null, 1000, 0, "k1", null)));
        AgentConversation conversation = new AgentConversation();
        conversation.setId("c1");
        when(conversationService.appendTurn(any(), any(), any(), any(), any(), any(), anyLong(), anyInt(), any()))
                .thenReturn(conversation);
        when(openAiClient.chatWithTools(anyString(), any(), anyString(), any(), anyBoolean(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenAnswer(i -> new OpenAiCompatibleClient.ChatResult(intent, 20, 1, 21));
        when(registry.getToolDefinitions(any())).thenAnswer(i -> {
            List<String> enabled = i.getArgument(0);
            return enabled == null ? List.of() : enabled.stream().map(AiChatServiceNavigationWorkflowTest::def).toList();
        });
        when(registry.execute(anyString(), anyString())).thenAnswer(i -> {
            calls.add(i.getArgument(0) + " " + i.getArgument(1));
            if (navResult == null) {
                return com.shimeta.mcp.McpToolInvoker.FAILURE_PREFIX + "timeout";
            }
            NavigationTurnTestAccess.capture(BASE, i.<String>getArgument(0).substring("mcp_d01__".length()), navResult);
            return "写给模型的原文，不能直接给用户";
        });

        service = new AiChatService(agentService, conversationService, gatewayService, openAiClient,
                mock(CustomHttpLlmClient.class), registry, mock(AgentToolSecretService.class),
                null, mock(KnowledgeBaseService.class), mock(ResourceAuthorizationService.class), null);

        var method = WorkflowService.class.getDeclaredMethod("navigation");
        method.setAccessible(true);
        WorkflowService templates = new WorkflowService(null, null, null, null, null, null);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var tree = mapper.valueToTree(method.invoke(templates));
        for (var node : tree.path("nodes")) {
            String id = node.path("id").asText();
            if ("go".equals(id) || "select".equals(id)) {
                ((com.fasterxml.jackson.databind.node.ObjectNode) node.path("config")).put("tool", "go".equals(id) ? GO : SELECT);
            }
        }
        String definition = mapper.writeValueAsString(tree);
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
        runtime = new WorkflowChatService(versions, new WorkflowExecutor(new WorkflowValidator()), null,
                mock(KnowledgeBaseService.class), service);
        runtime.setResources(mock(com.shimeta.workflow.WorkflowResources.class), workflows, users);
    }

    private WorkflowChatService.Run ask(String message, String device) {
        ChatRequest request = new ChatRequest();
        request.setMessage(message);
        request.setConversationId("conv-1");
        request.setNavigationBinding(new com.shimeta.mcp.NavigationTurn.Binding(device, "session-" + device));
        return runtime.run("w1", request, null);
    }

    private static Map<String, Object> candidates(String device) {
        return Map.of("device_id", device, "state", "disambiguate", "options", List.of(
                Map.of("name", "书店一", "floor", "L1", "unit", "101"), Map.of("name", "书店二", "floor", "L2", "unit", "202")));
    }

    private static Map<String, Object> route(String device) {
        return Map.of("device_id", device, "state", "guiding", "poi_id", "p2", "destination", "书店二",
                "summary", "约 2 分钟", "speak", "往前走到扶梯上二楼。",
                "map_url", BASE + "/api/svg?device=" + device + "&poi=p2");
    }

    @Test
    void candidatesThenPickSecondReturnsMap() {
        navResult = candidates("D01");
        var first = ask("书店怎么走", "D01");
        assertThat(first.result().reply()).contains("1. 书店一 L1 101", "2. 书店二 L2 202", "第几个");
        assertThat(first.card()).isNull();

        navResult = route("D01");
        var second = ask("第二家", "D01");
        assertThat(second.result().reply()).isEqualTo("往前走到扶梯上二楼。");
        assertThat(second.card().mapUrl()).contains("device=D01");
        assertThat(calls).hasSize(2);
        assertThat(calls.get(1)).startsWith(SELECT).contains("\"index\":1");
    }

    @Test
    void anotherDeviceCannotReuseCandidates() {
        navResult = candidates("D01");
        ask("书店怎么走", "D01");
        navResult = route("D02");
        ask("第二家", "D02");
        // D02 没有候选：不调 mall_select，按新的问路处理
        assertThat(calls.get(1)).startsWith(GO);
    }

    @Test
    void failureOrMissingToolNeverInventsRoute() {
        navResult = null;
        var failed = ask("书店怎么走", "D01");
        assertThat(failed.result().reply()).isEqualTo("服务暂时不可用，请稍后再试。");
        assertThat(failed.card()).isNull();

        navResult = Map.of("device_id", "D01", "state", "idle", "code", "NOT_FOUND", "speak", "未找到该目的地。");
        assertThat(ask("火星馆怎么走", "D01").result().reply()).isEqualTo("未找到该目的地。");

        when(registry.getToolDefinitions(any())).thenReturn(List.of());
        calls.clear();
        var missing = ask("书店怎么走", "D01");
        assertThat(missing.result().reply()).isEqualTo("服务暂时不可用，请稍后再试。");
        assertThat(calls).isEmpty();
    }

    @Test
    void unclearIntentAsksForClarification() {
        intent = "我觉得是问路";
        assertThat(ask("那个", "D01").result().reply()).startsWith("请说要去的完整店名");
        assertThat(calls).isEmpty();
    }

    @Test
    void choiceParsing() {
        assertThat(com.shimeta.workflow.Extractors.choice("第二家")).isEqualTo(1);
        assertThat(com.shimeta.workflow.Extractors.choice("就去第一个吧")).isZero();
        assertThat(com.shimeta.workflow.Extractors.choice("选3")).isEqualTo(2);
        assertThat(com.shimeta.workflow.Extractors.choice("我要两号")).isEqualTo(1);
        assertThat(com.shimeta.workflow.Extractors.choice("二楼有什么吃的")).isEqualTo(-1);
        assertThat(com.shimeta.workflow.Extractors.choice("第一次来怎么积分")).isEqualTo(-1);
    }
}
