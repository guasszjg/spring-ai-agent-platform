package com.shimeta.workflow;

import com.shimeta.security.CurrentActor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;

/** 上线规则：评测门禁和灰度。调用方负责先校验工作流归属。 */
@Service
public class WorkflowRuleService {

    private static final List<String> CHANNELS = List.of("api", "share", "im");

    public record Canary(String versionId, Integer version, int percent, List<String> channels) {
    }

    public record View(boolean gateEnabled, int minPassRate, Canary canary) {
    }

    private final WorkflowReleaseRuleRepository rules;
    private final WorkflowRecordRepository workflows;
    private final WorkflowVersionRepository versions;
    private final WorkflowEvalRunRepository runs;
    private final WorkflowEvalCaseRepository cases;
    private final WorkflowReleaseLogRepository logs;

    public WorkflowRuleService(WorkflowReleaseRuleRepository rules, WorkflowRecordRepository workflows,
                               WorkflowVersionRepository versions, WorkflowEvalRunRepository runs,
                               WorkflowEvalCaseRepository cases, WorkflowReleaseLogRepository logs) {
        this.rules = rules;
        this.workflows = workflows;
        this.versions = versions;
        this.runs = runs;
        this.cases = cases;
        this.logs = logs;
    }

    private WorkflowReleaseRule rule(String workflowId) {
        return rules.findById(workflowId).orElseGet(() -> new WorkflowReleaseRule(workflowId));
    }

    public View view(String workflowId) {
        WorkflowReleaseRule r = rule(workflowId);
        Canary canary = null;
        if (r.getCanaryVersionId() != null) {
            canary = new Canary(r.getCanaryVersionId(),
                    versions.findById(r.getCanaryVersionId()).map(WorkflowVersion::getVersionNo).orElse(null),
                    r.getCanaryPercent(), r.getCanaryChannels() == null || r.getCanaryChannels().isBlank()
                    ? List.of() : List.of(r.getCanaryChannels().split(",")));
        }
        return new View(r.isGateEnabled(), r.getMinPassRate(), canary);
    }

    public View gate(String workflowId, boolean enabled, int minPassRate) {
        WorkflowReleaseRule r = rule(workflowId);
        r.gate(enabled, minPassRate);
        rules.save(r);
        return view(workflowId);
    }

    /** versionId 为空是停止灰度 */
    public View canary(CurrentActor actor, String workflowId, String versionId, int percent, List<String> channels) {
        WorkflowRecord record = workflows.findById(workflowId).orElseThrow();
        WorkflowReleaseRule r = rule(workflowId);
        if (versionId == null || versionId.isBlank()) {
            if (r.getCanaryVersionId() != null) {
                Integer no = versions.findById(r.getCanaryVersionId()).map(WorkflowVersion::getVersionNo).orElse(null);
                r.canary(null, 0, null);
                rules.save(r);
                log(actor, workflowId, "CANARY_OFF", no, null);
            }
            return view(workflowId);
        }
        if (WorkflowRecord.ARCHIVED.equals(record.getStatus()) || !WorkflowRecord.ONLINE.equals(record.getReleaseState())) {
            throw new WorkflowException(HttpStatus.CONFLICT, "工作流上线后才能灰度");
        }
        WorkflowVersion version = versions.findById(versionId)
                .filter(v -> v.getWorkflowId().equals(workflowId) && !v.isDeleted())
                .orElseThrow(() -> new WorkflowException(HttpStatus.BAD_REQUEST, "请选择这个工作流已发布的版本"));
        if (version.getId().equals(record.getOnlineVersionId())) {
            throw new WorkflowException(HttpStatus.CONFLICT, "这个版本已经在线上");
        }
        checkGate(workflowId, version);
        List<String> wanted = channels == null ? List.of() : channels.stream().filter(CHANNELS::contains).toList();
        r.canary(version.getId(), percent, String.join(",", wanted));
        rules.save(r);
        log(actor, workflowId, "CANARY", version.getVersionNo(), r.getCanaryPercent() + "%");
        return view(workflowId);
    }

    /** 正式切换或下线后灰度作废 */
    public void clearCanary(String workflowId) {
        rules.findById(workflowId).filter(r -> r.getCanaryVersionId() != null).ifPresent(r -> {
            r.canary(null, 0, null);
            rules.save(r);
        });
    }

    public boolean isCanary(String workflowId, String versionId) {
        return rules.findById(workflowId).map(r -> versionId.equals(r.getCanaryVersionId())).orElse(false);
    }

    /** 门禁：没上过线的版本，最近一次评测的通过率要够。回滚到上过线的版本不拦 */
    public void checkGate(String workflowId, WorkflowVersion version) {
        WorkflowReleaseRule r = rules.findById(workflowId).orElse(null);
        if (r == null || !r.isGateEnabled()) {
            return;
        }
        boolean wasOnline = logs.findTop200ByWorkflowIdOrderByCreatedAtDesc(workflowId).stream()
                .anyMatch(l -> ("ONLINE".equals(l.getAction()) || "SWITCH".equals(l.getAction()))
                        && Integer.valueOf(version.getVersionNo()).equals(l.getToVersionNo()));
        if (wasOnline) {
            return;
        }
        WorkflowEvalRun run = runs.findFirstByWorkflowIdAndVersionNoAndStatusOrderByCreatedAtDesc(
                workflowId, version.getVersionNo(), WorkflowEvalRun.DONE).orElse(null);
        if (run == null || run.getTotal() < cases.countByWorkflowId(workflowId)) {
            throw new WorkflowException(HttpStatus.CONFLICT, "开了评测门禁：先对 v" + version.getVersionNo() + " 跑一次评测");
        }
        int rate = run.getTotal() == 0 ? 0 : run.getPassed() * 100 / run.getTotal();
        if (rate < r.getMinPassRate()) {
            throw new WorkflowException(HttpStatus.CONFLICT,
                    "评测通过率 " + rate + "%，低于要求的 " + r.getMinPassRate() + "%，不能上线");
        }
    }

    private void log(CurrentActor actor, String workflowId, String action, Integer version, String note) {
        logs.save(new WorkflowReleaseLog(workflowId, action, null, version, note, actor.getUserId(), actor.getUsername()));
    }
}
