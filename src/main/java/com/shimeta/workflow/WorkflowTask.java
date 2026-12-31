package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 一次不带会话的执行：开放接口、定时、Webhook 或批量运行 */
@Entity
@Table(name = "workflow_tasks")
public class WorkflowTask {
    public static final String QUEUED = "QUEUED";
    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";

    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "workflow_id", nullable = false, length = 64)
    private String workflowId;
    @Column(nullable = false, length = 12)
    private String source;
    @Column(name = "batch_id", length = 64)
    private String batchId;
    @Column(name = "trigger_id", length = 64)
    private String triggerId;
    @Column(name = "key_id", length = 64)
    private String keyId;
    @Column(nullable = false, length = 12)
    private String status;
    @Column(length = 2000)
    private String message;
    @Column(columnDefinition = "TEXT")
    private String inputs;
    @Column(columnDefinition = "TEXT")
    private String reply;
    @Column(length = 500)
    private String error;
    @Column(nullable = false)
    private long tokens;
    @Column(name = "duration_ms", nullable = false)
    private long durationMs;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    public WorkflowTask() {
    }

    public WorkflowTask(String id, String workflowId, String source, String batchId, String triggerId, String keyId,
                        String message, String inputs) {
        this.id = id;
        this.workflowId = workflowId;
        this.source = source;
        this.batchId = batchId;
        this.triggerId = triggerId;
        this.keyId = keyId;
        this.message = message;
        this.inputs = inputs;
        this.status = QUEUED;
        this.createdAt = LocalDateTime.now();
    }

    public void running() { this.status = RUNNING; }

    public void done(String reply, long tokens, long durationMs) {
        this.status = DONE;
        this.reply = reply;
        this.tokens = tokens;
        this.durationMs = durationMs;
        this.finishedAt = LocalDateTime.now();
    }

    public void failed(String error, long durationMs) {
        this.status = FAILED;
        this.error = error == null || error.length() <= 500 ? error : error.substring(0, 500);
        this.durationMs = durationMs;
        this.finishedAt = LocalDateTime.now();
    }

    public String getId() { return id; }
    public String getWorkflowId() { return workflowId; }
    public String getSource() { return source; }
    public String getBatchId() { return batchId; }
    public String getTriggerId() { return triggerId; }
    public String getKeyId() { return keyId; }
    public String getStatus() { return status; }
    public String getMessage() { return message; }
    public String getInputs() { return inputs; }
    public String getReply() { return reply; }
    public String getError() { return error; }
    public long getTokens() { return tokens; }
    public long getDurationMs() { return durationMs; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
