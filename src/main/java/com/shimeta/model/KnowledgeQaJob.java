package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** 文档问答对提取任务：后台按父块逐段调用大模型，结果进待审核列表 */
@Entity
@Table(name = "knowledge_qa_jobs")
public class KnowledgeQaJob {

    public static final String QUEUED = "QUEUED";
    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";

    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "knowledge_base_id", nullable = false, length = 64)
    private String knowledgeBaseId;
    @Column(name = "document_id", nullable = false, length = 64)
    private String documentId;
    @Column(name = "document_name", length = 255)
    private String documentName;
    @Column(nullable = false, length = 16)
    private String status = QUEUED;
    @Column(name = "provider_id", length = 64)
    private String providerId;
    @Column(name = "provider_name", length = 120)
    private String providerName;
    @Column(length = 120)
    private String model;
    @Column(name = "max_per_unit", nullable = false)
    private Integer maxPerUnit = 5;
    @Column(name = "total_units", nullable = false)
    private Integer totalUnits = 0;
    @Column(name = "done_units", nullable = false)
    private Integer doneUnits = 0;
    @Column(name = "failed_units", nullable = false)
    private Integer failedUnits = 0;
    @Column(nullable = false)
    private Integer extracted = 0;
    @Column(name = "prompt_tokens", nullable = false)
    private Long promptTokens = 0L;
    @Column(name = "completion_tokens", nullable = false)
    private Long completionTokens = 0L;
    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;
    @Column(name = "created_by", length = 64)
    private String createdBy;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
    @Column(name = "started_at")
    private LocalDateTime startedAt;
    @Column(name = "finished_at")
    private LocalDateTime finishedAt;

    @PrePersist
    void prePersist() {
        if (id == null || id.isBlank()) {
            id = "qaj-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }

    public boolean active() {
        return QUEUED.equals(status) || RUNNING.equals(status);
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getKnowledgeBaseId() { return knowledgeBaseId; }
    public void setKnowledgeBaseId(String knowledgeBaseId) { this.knowledgeBaseId = knowledgeBaseId; }
    public String getDocumentId() { return documentId; }
    public void setDocumentId(String documentId) { this.documentId = documentId; }
    public String getDocumentName() { return documentName; }
    public void setDocumentName(String documentName) { this.documentName = documentName; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getProviderId() { return providerId; }
    public void setProviderId(String providerId) { this.providerId = providerId; }
    public String getProviderName() { return providerName; }
    public void setProviderName(String providerName) { this.providerName = providerName; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public Integer getMaxPerUnit() { return maxPerUnit; }
    public void setMaxPerUnit(Integer maxPerUnit) { this.maxPerUnit = maxPerUnit; }
    public Integer getTotalUnits() { return totalUnits; }
    public void setTotalUnits(Integer totalUnits) { this.totalUnits = totalUnits; }
    public Integer getDoneUnits() { return doneUnits; }
    public void setDoneUnits(Integer doneUnits) { this.doneUnits = doneUnits; }
    public Integer getFailedUnits() { return failedUnits; }
    public void setFailedUnits(Integer failedUnits) { this.failedUnits = failedUnits; }
    public Integer getExtracted() { return extracted; }
    public void setExtracted(Integer extracted) { this.extracted = extracted; }
    public Long getPromptTokens() { return promptTokens; }
    public void setPromptTokens(Long promptTokens) { this.promptTokens = promptTokens; }
    public Long getCompletionTokens() { return completionTokens; }
    public void setCompletionTokens(Long completionTokens) { this.completionTokens = completionTokens; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getStartedAt() { return startedAt; }
    public void setStartedAt(LocalDateTime startedAt) { this.startedAt = startedAt; }
    public LocalDateTime getFinishedAt() { return finishedAt; }
    public void setFinishedAt(LocalDateTime finishedAt) { this.finishedAt = finishedAt; }
}
