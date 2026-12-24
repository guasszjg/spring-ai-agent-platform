package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** AI 生成任务（v2.1.0 C）：FAQ 相似问法等，结果先进待审核候选 */
@Entity
@Table(name = "knowledge_gen_jobs")
public class KnowledgeGenJob {

    public static final String KIND_FAQ_ALIAS = "FAQ_ALIAS";
    public static final String KIND_CHUNK_INDEX = "CHUNK_INDEX";

    public static final String QUEUED = "QUEUED";
    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 64)
    private String knowledgeBaseId;

    @Column(nullable = false, length = 32)
    private String kind = KIND_FAQ_ALIAS;

    @Column(nullable = false, length = 16)
    private String status = QUEUED;

    @Column(length = 64)
    private String providerId;

    @Column(length = 128)
    private String providerName;

    @Column(length = 128)
    private String model;

    @Column(nullable = false)
    private Integer perTarget = 3;

    /** 要处理的目标 ID（JSON 数组），顺序固定，doneUnits 之前的已处理 */
    @Column(columnDefinition = "TEXT")
    private String targetIds;

    @Column(nullable = false)
    private Integer totalUnits = 0;

    @Column(nullable = false)
    private Integer doneUnits = 0;

    @Column(nullable = false)
    private Integer failedUnits = 0;

    @Column(nullable = false)
    private Integer generated = 0;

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
            id = "gj-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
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
    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getProviderId() { return providerId; }
    public void setProviderId(String providerId) { this.providerId = providerId; }
    public String getProviderName() { return providerName; }
    public void setProviderName(String providerName) { this.providerName = providerName; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public Integer getPerTarget() { return perTarget; }
    public void setPerTarget(Integer perTarget) { this.perTarget = perTarget; }
    public String getTargetIds() { return targetIds; }
    public void setTargetIds(String targetIds) { this.targetIds = targetIds; }
    public Integer getTotalUnits() { return totalUnits; }
    public void setTotalUnits(Integer totalUnits) { this.totalUnits = totalUnits; }
    public Integer getDoneUnits() { return doneUnits; }
    public void setDoneUnits(Integer doneUnits) { this.doneUnits = doneUnits; }
    public Integer getFailedUnits() { return failedUnits; }
    public void setFailedUnits(Integer failedUnits) { this.failedUnits = failedUnits; }
    public Integer getGenerated() { return generated; }
    public void setGenerated(Integer generated) { this.generated = generated; }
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
