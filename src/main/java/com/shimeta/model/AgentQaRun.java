package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** 智能体问答评测的一次运行（v2.2 F）：MATCH 只测 FAQ 匹配，FULL 走完整问答 */
@Entity
@Table(name = "agent_qa_runs")
public class AgentQaRun {

    public static final String MODE_MATCH = "MATCH";
    public static final String MODE_FULL = "FULL";
    public static final String QUEUED = "QUEUED";
    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";
    /** 服务重启时还没跑完，可以续跑 */
    public static final String INTERRUPTED = "INTERRUPTED";

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 64)
    private String agentId;

    @Column(nullable = false, length = 8)
    private String mode;

    /** v4.0：一次基线对比的批次号；knowledgeMode 非空时覆盖智能体的知识库调用方式 */
    @Column(length = 64)
    private String batchId;

    @Column(length = 16)
    private String knowledgeMode;

    @Column(nullable = false, length = 16)
    private String status = QUEUED;

    @Column(length = 200)
    private String label;

    @Column(nullable = false)
    private Integer total = 0;

    @Column(nullable = false)
    private Integer done = 0;

    @Column(nullable = false)
    private Integer passed = 0;

    @Column(nullable = false)
    private Integer failed = 0;

    @Column(nullable = false)
    private Integer errors = 0;

    @Column(nullable = false)
    private Integer review = 0;

    @Column(columnDefinition = "TEXT")
    private String configJson;

    @Column(length = 300)
    private String drift;

    @Column(nullable = false)
    private Long promptTokens = 0L;

    @Column(nullable = false)
    private Long completionTokens = 0L;

    @Column(length = 500)
    private String errorMessage;

    @Column(length = 64)
    private String createdBy;

    private LocalDateTime createdAt;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;

    @PrePersist
    void prePersist() {
        if (id == null || id.isBlank()) {
            id = "qr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }

    public boolean active() {
        return QUEUED.equals(status) || RUNNING.equals(status);
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getAgentId() {
        return agentId;
    }

    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    public String getBatchId() {
        return batchId;
    }

    public void setBatchId(String batchId) {
        this.batchId = batchId;
    }

    public String getKnowledgeMode() {
        return knowledgeMode;
    }

    public void setKnowledgeMode(String knowledgeMode) {
        this.knowledgeMode = knowledgeMode;
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public Integer getTotal() {
        return total;
    }

    public void setTotal(Integer total) {
        this.total = total;
    }

    public Integer getDone() {
        return done;
    }

    public void setDone(Integer done) {
        this.done = done;
    }

    public Integer getPassed() {
        return passed;
    }

    public void setPassed(Integer passed) {
        this.passed = passed;
    }

    public Integer getFailed() {
        return failed;
    }

    public void setFailed(Integer failed) {
        this.failed = failed;
    }

    public Integer getErrors() {
        return errors;
    }

    public void setErrors(Integer errors) {
        this.errors = errors;
    }

    public Integer getReview() {
        return review;
    }

    public void setReview(Integer review) {
        this.review = review;
    }

    public String getConfigJson() {
        return configJson;
    }

    public void setConfigJson(String configJson) {
        this.configJson = configJson;
    }

    public String getDrift() {
        return drift;
    }

    public void setDrift(String drift) {
        this.drift = drift;
    }

    public Long getPromptTokens() {
        return promptTokens;
    }

    public void setPromptTokens(Long promptTokens) {
        this.promptTokens = promptTokens;
    }

    public Long getCompletionTokens() {
        return completionTokens;
    }

    public void setCompletionTokens(Long completionTokens) {
        this.completionTokens = completionTokens;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(LocalDateTime startedAt) {
        this.startedAt = startedAt;
    }

    public LocalDateTime getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(LocalDateTime finishedAt) {
        this.finishedAt = finishedAt;
    }
}
