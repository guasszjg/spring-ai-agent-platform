package com.shimeta.workflow;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkflowRunServiceTest {

    private final WorkflowRunRepository repository = mock(WorkflowRunRepository.class);
    private final WorkflowRunService service = new WorkflowRunService(repository, 30, Runnable::run);

    private WorkflowRun write(WorkflowExecutor.Result result, String failure, boolean stopped) {
        service.record(new WorkflowRunService.Entry("w1", 2, "api", "c1", "u", "我的手机13812345678",
                result, failure, stopped, 12, LocalDateTime.now()));
        ArgumentCaptor<WorkflowRun> saved = ArgumentCaptor.forClass(WorkflowRun.class);
        verify(repository, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
        return saved.getValue();
    }

    private static WorkflowExecutor.Result result(String port) {
        return new WorkflowExecutor.Result("好的", List.of(new WorkflowExecutor.Step("start", "START", "next", null),
                new WorkflowExecutor.Step("faq", "FAQ", port, "命中 13812345678", 3)), List.of(), List.of(), 7, 5,
                "m", null);
    }

    @Test
    void masksAndCutsSummaries() {
        assertEquals("电话138****5678", WorkflowRunService.summary("电话13812345678"));
        assertEquals("证件440101********123X", WorkflowRunService.summary("证件44010119900101123X"));
        assertEquals("sk-live****", WorkflowRunService.summary("sk-live-abcdefghijklmnop"));
        assertEquals("订单号 20261230123456789012", WorkflowRunService.summary("订单号 20261230123456789012"));
        assertEquals(WorkflowRunService.SUMMARY, WorkflowRunService.summary("长".repeat(900)).length());
    }

    @Test
    void recordsStatusPathAndTokens() {
        WorkflowRun ok = write(result("hit"), null, false);
        assertEquals(WorkflowRun.SUCCESS, ok.getStatus());
        assertEquals(",start,faq,", ok.getPath());
        assertEquals("我的手机138****5678", ok.getMessage());
        assertFalse(ok.getSteps().contains("13812345678"));
        assertEquals(7, ok.getPromptTokens());
        assertEquals(WorkflowRun.ERROR, write(result("error"), null, false).getStatus());
        assertEquals(WorkflowRun.STOPPED, write(result("hit"), null, true).getStatus());
        WorkflowRun failed = write(null, "超时", false);
        assertEquals(WorkflowRun.FAILED, failed.getStatus());
        assertEquals(",", failed.getPath());
    }

    @Test
    @SuppressWarnings("unchecked")
    void statsCountExitsAndFailures() {
        WorkflowRun hit = write(result("hit"), null, false);
        WorkflowRun error = write(result("error"), null, false);
        when(repository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(hit, error)));
        WorkflowRunService.Stats stats = service.stats("w1", 7, null, null);
        assertEquals(2, stats.total());
        assertEquals(0.5, stats.successRate());
        assertEquals(12, stats.p95Ms());
        assertEquals(7, stats.days().size());
        assertEquals(2, stats.days().get(6).total());
        assertEquals(1, stats.days().get(6).failed());
        assertEquals(2, stats.exits().size());
    }

    @Test
    void detailOfAnotherWorkflowIsNotFound() {
        WorkflowRun run = write(result("hit"), null, false);
        when(repository.findById("x")).thenReturn(java.util.Optional.of(run));
        assertEquals(2, service.detail("w1", "x").steps().size());
        assertThrows(WorkflowException.class, () -> service.detail("other", "x"));
    }
}
