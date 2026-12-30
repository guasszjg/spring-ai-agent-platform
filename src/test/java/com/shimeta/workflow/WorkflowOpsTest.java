package com.shimeta.workflow;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 点赞点踩归属、看板汇总、画布热力图、告警规则 */
class WorkflowOpsTest {

    private final LocalDateTime now = LocalDateTime.now();

    private WorkflowRun run(String status, String steps, long ms, String message, int minutesAgo) {
        return new WorkflowRun("r" + System.nanoTime(), "w1", 2, "share", "c", "visitor-1", status, null, message,
                "好的", ",start,", steps, ms, 1, 1, now.minusMinutes(minutesAgo));
    }

    private static final String OK = """
            [{"nodeId":"start","type":"START","port":"next","ms":1},{"nodeId":"faq","type":"FAQ","port":"hit","ms":10},
             {"nodeId":"end","type":"END","port":null,"ms":0}]""";
    private static final String BROKEN = """
            [{"nodeId":"start","type":"START","port":"next","ms":1},{"nodeId":"faq","type":"FAQ","port":"error","ms":30},
             {"nodeId":"down","type":"REPLY","port":"next","ms":0}]""";

    private WorkflowRunService service(WorkflowRunRepository repo) {
        return new WorkflowRunService(repo, 30, Runnable::run);
    }

    @Test
    void onlyTheCallerCanRateTheAnswer() {
        WorkflowRunRepository repo = mock(WorkflowRunRepository.class);
        WorkflowRun run = run("SUCCESS", OK, 10, "几点开门", 1);
        when(repo.findFirstByWorkflowIdAndMessageId("w1", "msg-1")).thenReturn(Optional.of(run));

        assertThat(service(repo).feedback("w1", "msg-1", "visitor-2", "down", "不对")).isFalse();
        assertThat(service(repo).feedback("w1", "msg-1", "visitor-1", "down", "电话 13812345678 不对")).isTrue();
        assertThat(run.getFeedback()).isEqualTo("down");
        assertThat(run.getFeedbackNote()).contains("138****5678");
        service(repo).feedback("w1", "msg-1", "visitor-1", null, null);
        assertThat(run.getFeedback()).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void statsAndHeatmapSummarizeRuns() {
        WorkflowRunRepository repo = mock(WorkflowRunRepository.class);
        WorkflowRun bad = run("ERROR", BROKEN, 30, "几点开门？", 1);
        bad.rate("down", "没答上");
        List<WorkflowRun> rows = List.of(bad, run("SUCCESS", OK, 10, "几点开门", 2));
        when(repo.findAll(any(Specification.class), any(Pageable.class))).thenReturn(new PageImpl<>(rows));

        WorkflowRunService.Stats stats = service(repo).stats("w1", 7, null, null);
        assertThat(stats.down()).isEqualTo(1);
        assertThat(stats.questions()).singleElement().satisfies(q -> {
            assertThat(q.total()).isEqualTo(2);
            assertThat(q.bad()).isEqualTo(1);
        });
        assertThat(stats.complaints()).singleElement();
        assertThat(stats.versions()).singleElement().satisfies(g -> assertThat(g.avgMs()).isEqualTo(20));

        WorkflowRunService.NodeStats heat = service(repo).nodeStats("w1", 7, null);
        assertThat(heat.nodes()).filteredOn(n -> n.nodeId().equals("faq")).singleElement().satisfies(n -> {
            assertThat(n.count()).isEqualTo(2);
            assertThat(n.errors()).isEqualTo(1);
            assertThat(n.avgMs()).isEqualTo(20);
        });
        assertThat(heat.edges()).contains(new WorkflowRunService.EdgeStat("faq", "error", "down", 1),
                new WorkflowRunService.EdgeStat("start", "next", "faq", 2));
    }

    @Test
    void alertsFireOnErrorsSlownessNodeStreakAndDependencies() {
        WorkflowAlertService.Config config = new WorkflowAlertService.Config(true, 20, 10, 3, "");
        List<WorkflowRun> broken = java.util.stream.IntStream.range(0, 5)
                .mapToObj(i -> run("ERROR", BROKEN, 12_000, "q", i)).toList();
        assertThat(WorkflowAlertService.evaluate(config, broken, now, List.of("知识库不可用")))
                .extracting(WorkflowAlertService.Alarm::kind)
                .containsExactly("ERROR_RATE", "SLOW", "NODE", "DEPENDENCY");

        // 最近一次成功就打断连续出错；样本不足不看出错率
        List<WorkflowRun> recovered = new java.util.ArrayList<>(List.of(run("SUCCESS", OK, 5, "q", 0)));
        recovered.addAll(broken.subList(0, 3));
        assertThat(WorkflowAlertService.evaluate(config, recovered, now, List.of())).isEmpty();
    }
}
