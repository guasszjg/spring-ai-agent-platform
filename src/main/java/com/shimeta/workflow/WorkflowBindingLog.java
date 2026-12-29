package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** 上线和回滚记录 */
@Entity
@Table(name = "agent_workflow_binding_logs")
public class WorkflowBindingLog {
    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "agent_id", nullable = false, length = 64)
    private String agentId;
    @Column(name = "workflow_id", nullable = false, length = 64)
    private String workflowId;
    @Column(name = "from_version_no")
    private Integer fromVersionNo;
    @Column(name = "to_version_no", nullable = false)
    private int toVersionNo;
    @Column(length = 200)
    private String reason;
    @Column(name = "actor_id", length = 64)
    private String actorId;
    @Column(name = "actor_name", length = 100)
    private String actorName;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public WorkflowBindingLog() {
    }

    public WorkflowBindingLog(String agentId, String workflowId, Integer fromVersionNo, int toVersionNo,
                              String reason, String actorId, String actorName) {
        this.id = UUID.randomUUID().toString();
        this.agentId = agentId;
        this.workflowId = workflowId;
        this.fromVersionNo = fromVersionNo;
        this.toVersionNo = toVersionNo;
        this.reason = reason;
        this.actorId = actorId;
        this.actorName = actorName;
        this.createdAt = LocalDateTime.now();
    }

    public Integer getFromVersionNo() { return fromVersionNo; }
    public int getToVersionNo() { return toVersionNo; }
    public String getReason() { return reason; }
    public String getActorName() { return actorName; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}