package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "workflow_alert_events")
public class WorkflowAlertEvent {
    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "workflow_id", nullable = false, length = 64)
    private String workflowId;
    @Column(nullable = false, length = 20)
    private String kind;
    @Column(nullable = false, length = 500)
    private String message;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public WorkflowAlertEvent() {
    }

    public WorkflowAlertEvent(String workflowId, String kind, String message, LocalDateTime createdAt) {
        this.id = UUID.randomUUID().toString();
        this.workflowId = workflowId;
        this.kind = kind;
        this.message = message.length() > 500 ? message.substring(0, 500) : message;
        this.createdAt = createdAt;
    }

    public String getKind() { return kind; }
    public String getMessage() { return message; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
