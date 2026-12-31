package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** 一个工作流的上线规则：评测门禁和灰度 */
@Entity
@Table(name = "workflow_release_rules")
public class WorkflowReleaseRule {
    @Id
    @Column(name = "workflow_id", length = 64)
    private String workflowId;
    @Column(name = "gate_enabled", nullable = false)
    private boolean gateEnabled;
    @Column(name = "min_pass_rate", nullable = false)
    private int minPassRate = 90;
    @Column(name = "canary_version_id", length = 64)
    private String canaryVersionId;
    @Column(name = "canary_percent", nullable = false)
    private int canaryPercent;
    @Column(name = "canary_channels", length = 100)
    private String canaryChannels;

    public WorkflowReleaseRule() {
    }

    public WorkflowReleaseRule(String workflowId) {
        this.workflowId = workflowId;
    }

    public void gate(boolean enabled, int minPassRate) {
        this.gateEnabled = enabled;
        this.minPassRate = Math.max(1, Math.min(100, minPassRate));
    }

    public void canary(String versionId, int percent, String channels) {
        this.canaryVersionId = versionId;
        this.canaryPercent = versionId == null ? 0 : Math.max(1, Math.min(99, percent));
        this.canaryChannels = versionId == null ? null : channels;
    }

    /** 这一轮要不要走灰度版本：同一个会话结果固定 */
    public boolean useCanary(String channel, String conversationId) {
        if (canaryVersionId == null) {
            return false;
        }
        if (canaryChannels != null && !canaryChannels.isBlank()
                && !java.util.List.of(canaryChannels.split(",")).contains(channel)) {
            return false;
        }
        return Math.floorMod(String.valueOf(conversationId).hashCode(), 100) < canaryPercent;
    }

    public String getWorkflowId() { return workflowId; }
    public boolean isGateEnabled() { return gateEnabled; }
    public int getMinPassRate() { return minPassRate; }
    public String getCanaryVersionId() { return canaryVersionId; }
    public int getCanaryPercent() { return canaryPercent; }
    public String getCanaryChannels() { return canaryChannels; }
}
