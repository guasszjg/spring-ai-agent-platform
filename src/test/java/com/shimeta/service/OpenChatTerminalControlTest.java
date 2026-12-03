package com.shimeta.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.PublicUrlResolver;
import com.shimeta.model.Agent;
import com.shimeta.model.AgentStatus;
import com.shimeta.model.AppUser;
import com.shimeta.model.ChatResponse;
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
    private OpenChatService service;
    private ClientCredential client;

    @BeforeEach
    void setUp() {
        service = new OpenChatService(agentRepository, aiChatService, auth, policyRepository, mock(AuditRecorder.class),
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

    private TerminalControlService.CallReservation granted() {
        return new TerminalControlService.CallReservation(true, null, java.time.LocalDate.now(), client);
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
}
