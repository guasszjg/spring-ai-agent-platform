package com.shimeta.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.PublicUrlResolver;
import com.shimeta.model.Agent;
import com.shimeta.model.AgentStatus;
import com.shimeta.model.AppUser;
import com.shimeta.model.ChatResponse;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.ClientCredential;
import com.shimeta.model.OpenApiChatRequest;
import com.shimeta.model.OpenApiKey;
import com.shimeta.repository.AgentRepository;
import com.shimeta.repository.GuardrailPolicyRepository;
import com.shimeta.security.OpenApiContext;
import com.shimeta.security.guardrail.ContentGuardService;
import com.shimeta.security.guardrail.InputGuardResult;
import com.shimeta.security.guardrail.OutputGuardResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 开放接口对话时接入终端的设备管控：输入上限、对话次数的占用与退还 */
class OpenChatTerminalControlTest {

    private final AgentRepository agentRepository = mock(AgentRepository.class);
    private final AiChatService aiChatService = mock(AiChatService.class);
    private final ResourceAuthorizationService auth = mock(ResourceAuthorizationService.class);
    private final GuardrailPolicyRepository policyRepository = mock(GuardrailPolicyRepository.class);
    private final ContentGuardService guard = mock(ContentGuardService.class);
    private final TerminalControlService terminal = mock(TerminalControlService.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private OpenChatService service;
    private ClientCredential client;

    @BeforeEach
    void setUp() {
        service = new OpenChatService(agentRepository, aiChatService, auth, policyRepository, audit,
                mock(UsageRecorder.class), new ObjectMapper(), guard, mock(AgentConversationService.class),
                mock(PublicUrlResolver.class));
        service.setTerminalControlService(terminal);

        Agent agent = new Agent();
        agent.setId("a1");
        agent.setStatus(AgentStatus.RUNNING);
        when(agentRepository.findById("a1")).thenReturn(Optional.of(agent));
        when(auth.canRunAgent(any(), any())).thenReturn(true);
        when(policyRepository.findById(anyString())).thenReturn(Optional.empty());
        when(guard.inspectInput(any(), anyString())).thenAnswer(inv -> InputGuardResult.allow(inv.getArgument(1), null, null));
        when(guard.inspectOutput(any(), any())).thenAnswer(inv -> OutputGuardResult.allow(inv.getArgument(1)));

        OpenApiKey key = new OpenApiKey();
        key.setId("k1");
        key.setScopes(List.of("chat"));
        AppUser owner = new AppUser();
        owner.setId("u1");
        owner.setUsername("dev");
        owner.setRole("DEVELOPER");
        OpenApiContext ctx = new OpenApiContext("req-1", key, owner, "127.0.0.1");
        client = new ClientCredential();
        client.setId("cli-1");
        client.setStatus("ACTIVE");
        ctx.setClient(client);
        OpenApiContext.set(ctx);
    }

    @AfterEach
    void tearDown() {
        OpenApiContext.clear();
    }

    private static OpenApiChatRequest request(String message) {
        OpenApiChatRequest r = new OpenApiChatRequest();
        r.setAgentId("a1");
        r.setMessage(message);
        r.setStream(false);
        return r;
    }

    private static Object code(Object result) {
        Object body = ((ResponseEntity<?>) result).getBody();
        return ((java.util.Map<?, ?>) ((com.shimeta.model.ApiResponse<?>) body).getData()).get("code");
    }

    @Test
    void navigationUsesAgentInputInsteadOfLegacyKeyOrigin() throws Exception {
        var req = new ObjectMapper().readValue("""
                {"agent_id":"a1","message":"带我去书店","stream":false,"device_id":"D01"}
                """, OpenApiChatRequest.class);
        assertThat(code(service.chat(req, null))).isEqualTo("navigation_device_mismatch");
        OpenApiContext.get().getKey().setNavigationDeviceId("D02");
        assertThat(code(service.chat(req, null))).isEqualTo("navigation_device_mismatch");
        agentRepository.findById("a1").orElseThrow().setToolsConfig("""
                [{"name":"mcp_d01__mall_navigate","enabled":true,"config":{"paramBindings":{"device_id":"nav_device"}}}]
                """);
        req.setInputs(java.util.Map.of("nav_device", "D01"));
        req.setDeviceId(null);
        req.setConversationId("foreign");
        assertThat(code(service.chat(req, null))).isEqualTo("navigation_session_mismatch");
        req.setConversationId("");
        when(terminal.reserveChatCall(client)).thenReturn(granted());
        var answer = new ChatResponse("a1", "agent", "路线", 10L, "m", 5);
        answer.setNavigation(new com.shimeta.mcp.NavigationTurn.MapCard("D01","S1","书店","步行","http://nav/map"));
        when(aiChatService.chat(any())).thenReturn(answer);
        var response = (ResponseEntity<?>) service.chat(req, null);
        var data = (java.util.Map<?,?>) ((com.shimeta.model.ApiResponse<?>) response.getBody()).getData();
        assertThat(((java.util.Map<?,?>) data.get("navigation")).get("device_id")).isEqualTo("D01");
        var captor = org.mockito.ArgumentCaptor.forClass(ChatRequest.class);
        verify(aiChatService).chat(captor.capture());
        assertThat(captor.getValue().getNavigationBinding().device()).isNull();
        assertThat(captor.getValue().getInputs().get("nav_device")).isEqualTo("D01");
        assertThat(captor.getValue().getNavigationBinding().session()).hasSize(64);
        var blocked = new java.util.HashMap<String,Object>();
        OpenChatService.addNavigation(blocked, answer, true);
        assertThat(blocked).isEmpty();
    }

    @Test
    void shareLinkKeepsPlatformAccountWhenNavigating() {
        OpenApiContext.get().getKey().setNavigationDeviceId("D02");
        OpenApiContext.get().getKey().setManagedBy(OpenApiKeyService.MANAGED_BY_SHARE_LINK);
        when(terminal.reserveChatCall(client)).thenReturn(granted());
        when(aiChatService.chat(any())).thenReturn(new ChatResponse("a1", "agent", "路线", 10L, "m", 5));
        var req = request("带我去书店");
        req.setEndUser("share:link1:visitor1");
        service.chat(req, null);
        var captor = org.mockito.ArgumentCaptor.forClass(ChatRequest.class);
        verify(aiChatService).chat(captor.capture());
        assertThat(captor.getValue().getAccount()).isEqualTo("share:link1:visitor1");
        assertThat(captor.getValue().getNavigationBinding().device()).isEqualTo("D02");
    }
    private TerminalControlService.CallReservation granted() {
        return new TerminalControlService.CallReservation(true, null, java.time.LocalDate.now(), client);
    }

    @Test
    void appliesKnowledgeBaseSelectionOnlyToTheCurrentRequest() throws Exception {
        OpenApiContext.get().getKey().setScopes(List.of("chat", "kb:read"));
        Agent agent = agentRepository.findById("a1").orElseThrow();
        agent.setKnowledgeBaseIds(List.of("kb-static"));
        when(terminal.reserveChatCall(client)).thenReturn(granted());
        when(aiChatService.chat(any())).thenReturn(new ChatResponse("a1", "agent", "回答", 10L, "m", 5));

        var request = new ObjectMapper().readValue("""
                {"agent_id":"a1","message":"你好","stream":false,"knowledge_base_ids":[" kb-runtime","kb-runtime"]}
                """, OpenApiChatRequest.class);
        assertThat(((ResponseEntity<?>) service.chat(request, null)).getStatusCode().value()).isEqualTo(200);
        request.setKnowledgeBaseIds(List.of());
        service.chat(request, null);
        service.chat(request("你好"), null);

        var captor = org.mockito.ArgumentCaptor.forClass(ChatRequest.class);
        verify(aiChatService, org.mockito.Mockito.times(3)).chat(captor.capture());
        assertThat(captor.getAllValues()).extracting(ChatRequest::getKnowledgeBaseOverride)
                .containsExactly(List.of("kb-runtime"), List.of(), null);
        assertThat(agent.getKnowledgeBaseIds()).containsExactly("kb-static");
        verify(auth).checkRequestedKnowledgeBases(any(), org.mockito.ArgumentMatchers.eq(List.of("kb-runtime")));
    }

    @Test
    void acceptsCamelCaseKnowledgeBaseIds() throws Exception {
        var request = new ObjectMapper().readValue("""
                {"agent_id":"a1","message":"你好","knowledgeBaseIds":["kb-camel"]}
                """, OpenApiChatRequest.class);
        assertThat(request.getKnowledgeBaseIds()).containsExactly("kb-camel");
    }

    @Test
    void rejectsTooManyKnowledgeBasesBeforeAnyLookup() {
        OpenApiContext.get().getKey().setScopes(List.of("chat", "kb:read"));
        var request = request("你好");
        request.setKnowledgeBaseIds(java.util.stream.IntStream.rangeClosed(1, OpenChatService.MAX_REQUEST_KNOWLEDGE_BASES + 1)
                .mapToObj(i -> "kb-" + i).toList());
        assertThat(((ResponseEntity<?>) service.chat(request, null)).getStatusCode().value()).isEqualTo(400);
        assertThat(code(service.chat(request, null))).isEqualTo("too_many_knowledge_bases");
        verify(auth, never()).checkRequestedKnowledgeBases(any(), any());
        verify(aiChatService, never()).chat(any());
    }

    @Test
    void auditsWhichKnowledgeBasesWereUsed() {
        OpenApiContext.get().getKey().setScopes(List.of("chat", "kb:read"));
        when(terminal.reserveChatCall(client)).thenReturn(granted());
        when(aiChatService.chat(any())).thenReturn(new ChatResponse("a1", "agent", "回答", 10L, "m", 5));
        var request = request("你好");
        request.setKnowledgeBaseIds(List.of("kb-a", "kb-b"));
        service.chat(request, null);
        verify(audit).record(org.mockito.ArgumentMatchers.eq("chat.invoke"), any(), any(), any(), any(), any(),
                org.mockito.ArgumentMatchers.eq("kb_override=kb-a,kb-b"));

        org.mockito.Mockito.doThrow(new IllegalArgumentException("一种知识来源")).when(auth)
                .checkRequestedKnowledgeBases(any(), org.mockito.ArgumentMatchers.eq(List.of("kb-mixed")));
        request.setKnowledgeBaseIds(List.of("kb-mixed"));
        assertThat(code(service.chat(request, null))).isEqualTo("mixed_knowledge_sources");
        verify(audit).record(org.mockito.ArgumentMatchers.eq("chat.denied"), any(), any(), any(),
                org.mockito.ArgumentMatchers.eq("mixed_knowledge_sources"), any(), org.mockito.ArgumentMatchers.eq("kb_override=kb-mixed"));
    }

    @Test
    void auditDetailIsTruncatedAndExplainsEmptyList() {
        assertThat(OpenChatService.knowledgeBaseAuditDetail(List.of())).isEqualTo("kb_override=[]（本次不使用知识库）");
        String longDetail = OpenChatService.knowledgeBaseAuditDetail(java.util.Collections.nCopies(10, "x".repeat(80)));
        assertThat(longDetail.length()).isLessThanOrEqualTo(501);
    }

    @Test
    void rejectsKnowledgeBaseSelectionWithoutScopeOrResourcePermission() {
        var request = request("你好");
        request.setKnowledgeBaseIds(List.of("kb-private"));
        assertThat(code(service.chat(request, null))).isEqualTo("scope_missing");
        OpenApiContext.get().getKey().setScopes(List.of("chat", "kb:read"));
        org.mockito.Mockito.doThrow(new IllegalStateException("无使用权限")).when(auth)
                .checkRequestedKnowledgeBases(any(), org.mockito.ArgumentMatchers.eq(List.of("kb-private")));
        assertThat(code(service.chat(request, null))).isEqualTo("kb_out_of_scope");
        verify(aiChatService, never()).chat(any());
    }

    @Test
    void rejectsWhenTotalCallsAreUsedUpWithoutCallingTheModel() {
        client.setChatCallLimit(100L);
        when(terminal.reserveChatCall(client)).thenReturn(
                new TerminalControlService.CallReservation(false, TerminalControlService.LimitHit.TOTAL, java.time.LocalDate.now(), client));
        Object result = service.chat(request("你好"), null);
        ResponseEntity<?> resp = (ResponseEntity<?>) result;
        assertThat(resp.getStatusCode().value()).isEqualTo(429);
        assertThat(code(result)).isEqualTo("call_limit_exceeded");
        assertThat(resp.getHeaders().getFirst("Retry-After")).isNull();
        verify(aiChatService, never()).chat(any());
    }

    @Test
    void rejectsWhenDailyCallsAreUsedUpWithRetryAfter() {
        client.setChatDailyLimit(10L);
        when(terminal.reserveChatCall(client)).thenReturn(
                new TerminalControlService.CallReservation(false, TerminalControlService.LimitHit.DAILY, java.time.LocalDate.now(), client));
        Object result = service.chat(request("你好"), null);
        ResponseEntity<?> resp = (ResponseEntity<?>) result;
        assertThat(resp.getStatusCode().value()).isEqualTo(429);
        assertThat(code(result)).isEqualTo("daily_call_limit_exceeded");
        assertThat(Long.parseLong(resp.getHeaders().getFirst("Retry-After"))).isBetween(1L, 86_400L);
        verify(aiChatService, never()).chat(any());
    }

    @Test
    void rejectsInputLongerThanTheTerminalLimitBeforeCounting() {
        when(terminal.checkInput(client, "很长的问题")).thenReturn("输入字符数 5 超过该接入终端的最大限制 3");
        Object result = service.chat(request("很长的问题"), null);
        assertThat(((ResponseEntity<?>) result).getStatusCode().value()).isEqualTo(422);
        assertThat(code(result)).isEqualTo("input_too_long");
        verify(terminal, never()).reserveChatCall(any());
    }

    @Test
    void countsSuccessfulCallsAndRefundsFailedOnes() {
        TerminalControlService.CallReservation reservation = granted();
        when(terminal.reserveChatCall(client)).thenReturn(reservation);
        ChatResponse ok = new ChatResponse("a1", "agent", "回答", 10L, "m", 5);
        when(aiChatService.chat(any())).thenReturn(ok);
        Object success = service.chat(request("你好"), null);
        assertThat(((ResponseEntity<?>) success).getStatusCode().value()).isEqualTo(200);
        verify(terminal, never()).releaseChatCall(any());

        when(aiChatService.chat(any())).thenThrow(new AiChatService.ModelCallException("模型调用失败：timeout", null));
        Object failed = service.chat(request("你好"), null);
        assertThat(((ResponseEntity<?>) failed).getStatusCode().value()).isEqualTo(502);
        verify(terminal).releaseChatCall(reservation);
    }

    @Test
    void passesWebSearchQuotaToTheModelAndFlagsLimitedReplies() {
        when(terminal.reserveChatCall(client)).thenReturn(granted());
        client.setWebSearchDailyLimit(3L);
        TerminalControlService.TerminalWebSearchQuota quota = new TerminalControlService.TerminalWebSearchQuota(terminal, client);
        when(terminal.webSearchQuota(client)).thenReturn(quota);
        when(terminal.reserveWebSearch(client)).thenReturn(
                new TerminalControlService.CallReservation(false, TerminalControlService.LimitHit.DAILY, java.time.LocalDate.now(), client));
        org.mockito.ArgumentCaptor<com.shimeta.model.ChatRequest> captor = org.mockito.ArgumentCaptor.forClass(com.shimeta.model.ChatRequest.class);
        when(aiChatService.chat(captor.capture())).thenAnswer(inv -> {
            // 模型想联网，但次数已用完：工具拿到提示，对话照常回答
            com.shimeta.model.ChatRequest req = inv.getArgument(0);
            assertThat(req.getWebSearchQuota().acquire().allowed()).isFalse();
            return new ChatResponse("a1", "agent", "暂时无法联网，根据已有信息回答", 10L, "m", 5);
        });

        Object result = service.chat(request("今天深圳天气"), null);
        ResponseEntity<?> resp = (ResponseEntity<?>) result;
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        java.util.Map<?, ?> data = (java.util.Map<?, ?>) ((com.shimeta.model.ApiResponse<?>) resp.getBody()).getData();
        assertThat(data.get("web_search_limited")).isEqualTo("daily");
        assertThat(data.get("web_searched")).isEqualTo(false);
        assertThat(data.get("web_search_count")).isEqualTo(0);
        assertThat(captor.getValue().getWebSearchQuota()).isInstanceOf(com.shimeta.tool.WebSearchCounter.class);
    }

    @Test
    void reportsHowManyWebSearchesTheReplyUsed() {
        when(terminal.reserveChatCall(client)).thenReturn(granted());
        when(aiChatService.chat(any())).thenAnswer(inv -> {
            com.shimeta.model.ChatRequest req = inv.getArgument(0);
            // 两次成功的搜索，一次失败退还
            req.getWebSearchQuota().acquire();
            req.getWebSearchQuota().acquire();
            req.getWebSearchQuota().acquire().refund().run();
            return new ChatResponse("a1", "agent", "联网后的回答", 10L, "m", 5);
        });
        ResponseEntity<?> resp = (ResponseEntity<?>) service.chat(request("今天新闻"), null);
        java.util.Map<?, ?> data = (java.util.Map<?, ?>) ((com.shimeta.model.ApiResponse<?>) resp.getBody()).getData();
        assertThat(data.get("web_searched")).isEqualTo(true);
        assertThat(data.get("web_search_count")).isEqualTo(2);
        assertThat(data.containsKey("web_search_limited")).isFalse();
    }

    @Test
    void terminalIsChargedOnceEvenWhenTheReplySearchesThreeTimes() {
        when(terminal.reserveChatCall(client)).thenReturn(granted());
        when(terminal.webSearchQuota(client)).thenReturn(new TerminalControlService.TerminalWebSearchQuota(terminal, client));
        when(terminal.reserveWebSearch(client)).thenReturn(granted());
        when(aiChatService.chat(any())).thenAnswer(inv -> {
            com.shimeta.tool.WebSearchQuota q = ((com.shimeta.model.ChatRequest) inv.getArgument(0)).getWebSearchQuota();
            q.acquire();
            q.acquire();
            q.acquire();
            return new ChatResponse("a1", "agent", "联网后的回答", 10L, "m", 5);
        });
        ResponseEntity<?> resp = (ResponseEntity<?>) service.chat(request("今天新闻"), null);
        java.util.Map<?, ?> data = (java.util.Map<?, ?>) ((com.shimeta.model.ApiResponse<?>) resp.getBody()).getData();
        assertThat(data.get("web_searched")).isEqualTo(true);
        assertThat(data.get("web_search_count")).as("实际搜索次数照实返回").isEqualTo(3);
        verify(terminal, org.mockito.Mockito.times(1)).reserveWebSearch(client);
        verify(terminal, never()).releaseWebSearch(any());
    }

    @Test
    void countsWebSearchesEvenWithoutATerminal() {
        OpenApiContext.get().setClient(null);
        when(aiChatService.chat(any())).thenAnswer(inv -> {
            ((com.shimeta.model.ChatRequest) inv.getArgument(0)).getWebSearchQuota().acquire();
            return new ChatResponse("a1", "agent", "回答", 10L, "m", 5);
        });
        ResponseEntity<?> resp = (ResponseEntity<?>) service.chat(request("你好"), null);
        java.util.Map<?, ?> data = (java.util.Map<?, ?>) ((com.shimeta.model.ApiResponse<?>) resp.getBody()).getData();
        assertThat(data.get("web_searched")).isEqualTo(true);
        assertThat(data.get("web_search_count")).isEqualTo(1);
        verify(terminal, never()).reserveChatCall(any());
    }

    @Test
    void repliesWithoutWebSearchHaveNoLimitFlag() {
        when(terminal.reserveChatCall(client)).thenReturn(granted());
        when(terminal.webSearchQuota(client)).thenReturn(new TerminalControlService.TerminalWebSearchQuota(terminal, client));
        when(aiChatService.chat(any())).thenReturn(new ChatResponse("a1", "agent", "回答", 10L, "m", 5));
        ResponseEntity<?> resp = (ResponseEntity<?>) service.chat(request("你好"), null);
        java.util.Map<?, ?> data = (java.util.Map<?, ?>) ((com.shimeta.model.ApiResponse<?>) resp.getBody()).getData();
        assertThat(data.containsKey("web_search_limited")).isFalse();
        assertThat(data.get("web_searched")).isEqualTo(false);
        assertThat(data.get("web_search_count")).isEqualTo(0);
        verify(terminal, never()).reserveWebSearch(any());
    }
}
