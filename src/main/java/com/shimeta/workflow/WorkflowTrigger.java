package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 定时或 Webhook 触发器。用线上版本、按负责人身份执行 */
@Entity
@Table(name = "workflow_triggers")
public class WorkflowTrigger {
    public static final String SCHEDULE = "SCHEDULE";
    public static final String WEBHOOK = "WEBHOOK";

    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "workflow_id", nullable = false, length = 64)
    private String workflowId;
    @Column(nullable = false, length = 12)
    private String type;
    @Column(nullable = false, length = 60)
    private String name;
    @Column(nullable = false)
    private boolean enabled;
    @Column(length = 100)
    private String cron;
    @Column(length = 2000)
    private String message;
    @Column(columnDefinition = "TEXT")
    private String inputs;
    @Column(name = "token_hash", length = 64)
    private String tokenHash;
    @Column(name = "notify_cipher", columnDefinition = "TEXT")
    private String notifyCipher;
    @Column(name = "next_at")
    private LocalDateTime nextAt;
    @Column(name = "last_at")
    private LocalDateTime lastAt;
    @Column(name = "last_status", length = 12)
    private String lastStatus;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public WorkflowTrigger() {
    }

    public WorkflowTrigger(String id, String workflowId, String type) {
        this.id = id;
        this.workflowId = workflowId;
        this.type = type;
        this.createdAt = LocalDateTime.now();
    }

    public void set(String name, boolean enabled, String cron, String message, String inputs, String notifyCipher) {
        this.name = name;
        this.enabled = enabled;
        this.cron = cron;
        this.message = message;
        this.inputs = inputs;
        this.notifyCipher = notifyCipher;
    }

    public void token(String hash) { this.tokenHash = hash; }
    public void next(LocalDateTime at) { this.nextAt = at; }

    public void fired(String status) {
        this.lastAt = LocalDateTime.now();
        this.lastStatus = status;
    }

    public String getId() { return id; }
    public String getWorkflowId() { return workflowId; }
    public String getType() { return type; }
    public String getName() { return name; }
    public boolean isEnabled() { return enabled; }
    public String getCron() { return cron; }
    public String getMessage() { return message; }
    public String getInputs() { return inputs; }
    public String getNotifyCipher() { return notifyCipher; }
    public LocalDateTime getNextAt() { return nextAt; }
    public LocalDateTime getLastAt() { return lastAt; }
    public String getLastStatus() { return lastStatus; }
}
