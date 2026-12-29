package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 工作流智能体的线上版本。没有记录的智能体是普通智能体。 */
@Entity
@Table(name = "agent_workflow_bindings")
public class WorkflowBinding {
    @Id
    @Column(name = "agent_id", length = 64)
    private String agentId;
    @Column(name = "workflow_id", nullable = false, length = 64)
    private String workflowId;
    @Column(name = "online_version_id", nullable = false, length = 64)
    private String onlineVersionId;
    @Column(nullable = false)
    private long revision = 1;
    @Column(name = "updated_by", length = 64)
    private String updatedBy;
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public WorkflowBinding() {
    }

    public WorkflowBinding(String agentId, String workflowId, String onlineVersionId, String updatedBy) {
        this.agentId = agentId;
        this.workflowId = workflowId;
        this.onlineVersionId = onlineVersionId;
        this.updatedBy = updatedBy;
        this.updatedAt = LocalDateTime.now();
    }

    public String getAgentId() { return agentId; }
    public String getWorkflowId() { return workflowId; }
    public String getOnlineVersionId() { return onlineVersionId; }
    public long getRevision() { return revision; }
    public String getUpdatedBy() { return updatedBy; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }

    public void switchTo(String versionId, String actorId) {
        this.onlineVersionId = versionId;
        this.revision++;
        this.updatedBy = actorId;
        this.updatedAt = LocalDateTime.now();
    }
}