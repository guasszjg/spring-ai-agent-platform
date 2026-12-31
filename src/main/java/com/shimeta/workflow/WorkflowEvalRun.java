package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 一次评测。versionNo 为空表示跑的是草稿；逐题结果存 JSON */
@Entity
@Table(name = "workflow_eval_runs")
public class WorkflowEvalRun {
    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";

    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "workflow_id", nullable = false, length = 64)
    private String workflowId;
    @Column(name = "version_no")
    private Integer versionNo;
    @Column(nullable = false, length = 12)
    private String status;
    @Column(nullable = false)
    private int total;
    @Column(nullable = false)
    private int passed;
    @Column(columnDefinition = "TEXT")
    private String results;
    @Column(length = 500)
    private String error;
    @Column(name = "created_by", length = 100)
    private String createdBy;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    public WorkflowEvalRun() {
    }

    public WorkflowEvalRun(String id, String workflowId, Integer versionNo, int total, String createdBy) {
        this.id = id;
        this.workflowId = workflowId;
        this.versionNo = versionNo;
        this.status = RUNNING;
        this.total = total;
        this.createdBy = createdBy;
        this.createdAt = LocalDateTime.now();
    }

    public void progress(int passed, String results) {
        this.passed = passed;
        this.results = results;
    }

    public void finish(String status, String error) {
        this.status = status;
        this.error = error == null || error.length() <= 500 ? error : error.substring(0, 500);
        this.finishedAt = LocalDateTime.now();
    }

    public String getId() { return id; }
    public String getWorkflowId() { return workflowId; }
    public Integer getVersionNo() { return versionNo; }
    public String getStatus() { return status; }
    public int getTotal() { return total; }
    public int getPassed() { return passed; }
    public String getResults() { return results; }
    public String getError() { return error; }
    public String getCreatedBy() { return createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
