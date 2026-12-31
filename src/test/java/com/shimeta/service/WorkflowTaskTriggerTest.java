package com.shimeta.service;

import com.shimeta.config.SecretCrypto;
import com.shimeta.workflow.WorkflowException;
import com.shimeta.workflow.WorkflowTrigger;
import com.shimeta.workflow.WorkflowTriggerRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 定时表达式限制、Webhook 凭证和参数合并 */
class WorkflowTaskTriggerTest {

    private final WorkflowTriggerRepository repo = mock(WorkflowTriggerRepository.class);
    private final WorkflowTaskService tasks = mock(WorkflowTaskService.class);
    private final WorkflowTriggerService service = new WorkflowTriggerService(repo, tasks, new SecretCrypto("unit-test"));

    @Test
    void cronMustBeValidAndNotTooFrequent() {
        assertThatCode(() -> WorkflowTriggerService.checkCron("0 30 9 * * *")).doesNotThrowAnyException();
        assertThatThrownBy(() -> WorkflowTriggerService.checkCron("0 * * * * *")).hasMessageContaining("5 分钟");
        assertThatThrownBy(() -> WorkflowTriggerService.checkCron("每天")).isInstanceOf(WorkflowException.class);
    }

    @Test
    void webhookTokenIsReturnedOnceAndBodyBecomesInputs() {
        when(repo.findByWorkflowIdOrderByCreatedAtAsc("w1")).thenReturn(List.of());
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
        WorkflowTriggerService.View created = service.create("w1", new WorkflowTriggerService.Save("WEBHOOK", "订单", true,
                null, "默认内容", Map.of("a", "1", "b", "2"), null, false));
        assertThat(created.token()).hasSize(32);
        assertThatThrownBy(() -> service.create("w1", new WorkflowTriggerService.Save("WEBHOOK", "坏地址", true, null, null,
                null, "http://127.0.0.1/x", false))).hasMessageContaining("机器人");

        ArgumentCaptor<WorkflowTrigger> saved = ArgumentCaptor.forClass(WorkflowTrigger.class);
        verify(repo).save(saved.capture());
        when(repo.findByTokenHash(OpenApiKeyService.sha256(created.token()))).thenReturn(Optional.of(saved.getValue()));
        when(tasks.enqueue(anyString(), any(), any())).thenReturn(new WorkflowTaskService.Submitted("task-1", null));

        assertThat(service.fire("x".repeat(32), Map.of())).isNull();
        assertThat(service.fire(created.token(), Map.of("message", "来单了", "b", 3))).isEqualTo("task-1");
        verify(tasks).enqueue(eq("w1"), eq(new WorkflowTaskService.Item("来单了", Map.of("a", "1", "b", 3))), any());
    }
}
