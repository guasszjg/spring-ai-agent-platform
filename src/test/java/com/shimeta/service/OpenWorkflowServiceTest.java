package com.shimeta.service;

import com.shimeta.model.AgentConversation;
import com.shimeta.model.ApiResponse;
import com.shimeta.model.AppUser;
import com.shimeta.model.OpenApiKey;
import com.shimeta.model.OpenWorkflowRequest;
import com.shimeta.repository.AgentConversationMessageRepository;
import com.shimeta.repository.AgentConversationRepository;
import com.shimeta.repository.GuardrailPolicyRepository;
import com.shimeta.security.OpenApiContext;
import com.shimeta.security.guardrail.ContentGuardService;
import com.shimeta.security.guardrail.InputGuardResult;
import com.shimeta.security.guardrail.OutputGuardResult;
import com.shimeta.workflow.WorkflowExecutor;
import com.shimeta.workflow.WorkflowRecord;
import com.shimeta.workflow.WorkflowRecordRepository;
import com.shimeta.workflow.WorkflowVersionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 工作流开放接口：旧凭证调不了，新凭证按范围调用，会话按凭证和用户隔开 */
class OpenWorkflowServiceTest {

    private final WorkflowRecordRepository workflows = mock(WorkflowRecordRepository.class);
    private final WorkflowChatService runtime = mock(WorkflowChatService.class);
    private final AgentConversationService conversations = mock(AgentConversationService.class);
    private final ContentGuardService guard = mock(ContentGuardService.class);
    private final OpenApiKey key = new OpenApiKey();
    private final AppUser owner = new AppUser();
    private final WorkflowRecord record = new WorkflowRecord();
    private OpenWorkflowService service;

    @BeforeEach
    void setUp() {
        owner.setId("u1");
        owner.setUsername("alice");
        owner.setRole("DEVELOPER");
        key.setScopes(List.of("workflows:run"));
        record.setId("w1");
        record.setOwnerId("u1");
        record.setName("问答");
        record.release("v1", WorkflowRecord.ONLINE);
        when(workflows.findById("w1")).thenReturn(Optional.of(record));
        OpenApiContext.set(new OpenApiContext("req-1", key, owner, "127.0.0.1"));
        InputGuardResult input = mock(InputGuardResult.class);
        when(input.getProcessedText()).thenReturn("几点开门");
        when(guard.inspectInput(any(), anyString())).thenReturn(input);
        OutputGuardResult output = mock(OutputGuardResult.class);
        when(output.getProcessedText()).thenReturn("十点开门");
        when(guard.inspectOutput(any(), any())).thenReturn(output);
        service = new OpenWorkflowService(workflows, mock(WorkflowVersionRepository.class), runtime, conversations,
                mock(AgentConversationRepository.class), mock(AgentConversationMessageRepository.class),
                mock(GuardrailPolicyRepository.class), guard, mock(AuditRecorder.class), mock(UsageRecorder.class),
                mock(com.shimeta.config.PublicUrlResolver.class));
    }

    @AfterEach
    void tearDown() {
        OpenApiContext.clear();
    }

    private Object send(String conversation) {
        return service.send("w1", new OpenWorkflowRequest("几点开门", Map.of(), conversation, "u-9", "blocking"), null);
    }

    @SuppressWarnings("unchecked")
    private static String code(Object response) {
        return String.valueOf(((ApiResponse<Map<String, Object>>) ((ResponseEntity<?>) response).getBody()).getData().get("code"));
    }

    @Test
    void oldKeysAndOutOfScopeWorkflowsAreRejected() {
        key.setScopes(List.of("chat"));
        assertThat(code(send(null))).isEqualTo("scope_missing");

        key.setScopes(List.of("workflows:run"));
        key.setWorkflowScope(List.of("other"));
        assertThat(code(send(null))).isEqualTo("workflow_out_of_scope");

        key.setWorkflowScope(List.of());
        record.setOwnerId("someone-else");
        assertThat(code(send(null))).isEqualTo("workflow_out_of_scope");

        record.setOwnerId("u1");
        record.release("v1", WorkflowRecord.OFFLINE);
        assertThat(((ResponseEntity<?>) send(null)).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        verify(runtime, never()).run(anyString(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void runsAndSavesConversationUnderTheWorkflow() {
        var result = new WorkflowExecutor.Result("十点开门", List.of(), List.of(), List.of(), 5, 2, "m", null);
        when(runtime.run(eq("w1"), any(), isNull())).thenAnswer(i -> new WorkflowChatService.Run(result, null,
                i.<com.shimeta.model.ChatRequest>getArgument(1).getNewConversationId(), 3));
        AgentConversation saved = new AgentConversation();
        saved.setId("c1");
        when(conversations.appendTurn(anyString(), any(), anyString(), anyString(), anyString(), anyString(), anyLong(),
                anyInt(), anyString())).thenReturn(saved);

        ResponseEntity<?> response = (ResponseEntity<?>) send(null);

        Map<String, Object> data = ((ApiResponse<Map<String, Object>>) response.getBody()).getData();
        assertThat(data).containsEntry("reply", "十点开门").containsEntry("workflow_version", 3);
        assertThat((String) data.get("conversation_id")).startsWith("conv-");
        verify(conversations).appendTurn(eq("wf:w1"), isNull(), startsWith("key:"), eq("几点开门"), eq("十点开门"),
                eq("m"), anyLong(), eq(7), anyString());
    }

    @Test
    void anotherUsersConversationCannotBeContinued() {
        when(conversations.belongsToCaller(eq("wf:w1"), eq("c-other"), anyString())).thenReturn(false);
        assertThat(code(send("c-other"))).isEqualTo("conversation_not_found");
    }
}
