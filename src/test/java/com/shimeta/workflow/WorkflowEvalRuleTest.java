package com.shimeta.workflow;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 上线门禁和灰度分流 */
class WorkflowEvalRuleTest {

    private final WorkflowReleaseRuleRepository rules = mock(WorkflowReleaseRuleRepository.class);
    private final WorkflowEvalRunRepository runs = mock(WorkflowEvalRunRepository.class);
    private final WorkflowEvalCaseRepository cases = mock(WorkflowEvalCaseRepository.class);
    private final WorkflowReleaseLogRepository logs = mock(WorkflowReleaseLogRepository.class);
    private final WorkflowRuleService service = new WorkflowRuleService(rules, mock(WorkflowRecordRepository.class),
            mock(WorkflowVersionRepository.class), runs, cases, logs);

    private final WorkflowVersion v2 = new WorkflowVersion("v2id", "w1", 2, "{}", 1, null, "u1");

    private void gate(int min) {
        WorkflowReleaseRule rule = new WorkflowReleaseRule("w1");
        rule.gate(true, min);
        when(rules.findById("w1")).thenReturn(Optional.of(rule));
        when(cases.countByWorkflowId("w1")).thenReturn(4L);
    }

    private void lastRun(int total, int passed) {
        WorkflowEvalRun run = new WorkflowEvalRun("r", "w1", 2, total, "a");
        run.progress(passed, "[]");
        run.finish(WorkflowEvalRun.DONE, null);
        when(runs.findFirstByWorkflowIdAndVersionNoAndStatusOrderByCreatedAtDesc("w1", 2, "DONE"))
                .thenReturn(Optional.of(run));
    }

    @Test
    void gateNeedsAFreshPassingRun() {
        gate(90);
        assertThatThrownBy(() -> service.checkGate("w1", v2)).hasMessageContaining("跑一次评测");
        lastRun(3, 3);
        assertThatThrownBy(() -> service.checkGate("w1", v2)).hasMessageContaining("跑一次评测");
        lastRun(4, 3);
        assertThatThrownBy(() -> service.checkGate("w1", v2)).hasMessageContaining("75%");
        lastRun(4, 4);
        assertThatCode(() -> service.checkGate("w1", v2)).doesNotThrowAnyException();
    }

    @Test
    void rollingBackToAPreviouslyOnlineVersionIsNotBlocked() {
        gate(90);
        when(logs.findTop200ByWorkflowIdOrderByCreatedAtDesc("w1"))
                .thenReturn(List.of(new WorkflowReleaseLog("w1", "SWITCH", 1, 2, null, "u1", "a")));
        assertThatCode(() -> service.checkGate("w1", v2)).doesNotThrowAnyException();
    }

    @Test
    void canarySplitsByConversationAndChannel() {
        WorkflowReleaseRule rule = new WorkflowReleaseRule("w1");
        assertThat(rule.useCanary("api", "c1")).isFalse();
        rule.canary("v2id", 30, "share");
        long hit = java.util.stream.IntStream.range(0, 1000).filter(i -> rule.useCanary("share", "conv-" + i)).count();
        assertThat(hit).isBetween(230L, 370L);
        assertThat(rule.useCanary("share", "conv-1")).isEqualTo(rule.useCanary("share", "conv-1"));
        assertThat(java.util.stream.IntStream.range(0, 100).anyMatch(i -> rule.useCanary("api", "conv-" + i))).isFalse();
    }
}
