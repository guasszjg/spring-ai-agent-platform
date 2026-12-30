package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** 上线、切换版本、下线的记录 */
@Entity
@Table(name = "workflow_release_logs")
public class WorkflowReleaseLog {

    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "workflow_id", nullable = false, length = 64)
    private String workflowId;
    @Column(nullable = false, length = 16)
    private String action;
    @Column(name = "from_version_no")
    private Integer fromVersionNo;
    @Column(name = "to_version_no")
    private Integer toVersionNo;
    @Column(length = 200)
    private String reason;
    @Column(name = "actor_id", length = 64)
    private String actorId;
    @Column(name = "actor_name", length = 100)
    private String actorName;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    protected WorkflowReleaseLog() {
    }

    public WorkflowReleaseLog(String workflowId, String action, Integer from, Integer to, String reason,
                              String actorId, String actorName) {
        this.id = UUID.randomUUID().toString();
        this.workflowId = workflowId;
        this.action = action;
        this.fromVersionNo = from;
        this.toVersionNo = to;
        this.reason = reason;
        this.actorId = actorId;
        this.actorName = actorName;
        this.createdAt = LocalDateTime.now();
    }

    public String getAction() { return action; }
    public Integer getFromVersionNo() { return fromVersionNo; }
    public Integer getToVersionNo() { return toVersionNo; }
    public String getReason() { return reason; }
    public String getActorName() { return actorName; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
