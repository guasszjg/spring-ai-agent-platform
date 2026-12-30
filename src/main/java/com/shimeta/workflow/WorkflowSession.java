package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 一个会话的工作流变量 */
@Entity
@Table(name = "workflow_sessions")
public class WorkflowSession {

    @Id
    @Column(length = 64)
    private String id;
    @Column(nullable = false, columnDefinition = "TEXT")
    private String data;
    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    protected WorkflowSession() {
    }

    public WorkflowSession(String id, String data, LocalDateTime expiresAt) {
        this.id = id;
        this.data = data;
        this.expiresAt = expiresAt;
    }

    public String getData() {
        return data;
    }

    public LocalDateTime getExpiresAt() {
        return expiresAt;
    }
}
