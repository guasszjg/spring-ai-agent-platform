package com.shimeta.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "knowledge_documents", indexes = {
    @Index(name = "idx_kdoc_kb_id", columnList = "knowledgeBaseId"),
    @Index(name = "idx_kdoc_ext_id", columnList = "externalDocId")
})
@JsonIgnoreProperties({"hibernateLazyInitializer", "handler"})
public class KnowledgeDocument {

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 64)
    private String knowledgeBaseId;

    @Column(length = 128)
    private String externalDocId;

    @Column(nullable = false, length = 255)
    private String name;

    @Column(length = 32)
    private String extension;

    private Long fileSize = 0L;

    private Long wordCount = 0L;

    private Long tokenCount = 0L;

    /**
     * 索引状态：waiting (排队), indexing (处理中), completed (已完成), error (失败)
     */
    @Column(length = 32)
    private String indexingStatus = "waiting";

    @Column(columnDefinition = "TEXT")
    private String errorMessage;

    @Column(name = "current_revision_id", length = 64)
    private String currentRevisionId;

    @Column(length = 64)
    private String sha256;

    @Column(name = "object_key", length = 512)
    private String objectKey;

    @Column(name = "file_format", length = 32)
    private String fileFormat;

    @Column(name = "parser_type", length = 32)
    private String parserType = "DIRECT";

    @Column(name = "is_scanned")
    private Boolean isScanned = false;

    /** 自定义分块设置（JSON），为空表示默认；重建索引时沿用 */
    @Column(name = "chunk_settings", columnDefinition = "TEXT")
    private String chunkSettings;

    /** 取图时没收录的图各有多少张（V79，JSON：decorative / tooSmall / failed / overLimit） */
    @Column(name = "figure_skip_stats", length = 200)
    private String figureSkipStats;

    /** 图片处理统计（V81，JSON，见 FigureStats）：取图耗时、识别调用次数、缓存命中、token、识别耗时 */
    @Column(name = "figure_stats", columnDefinition = "TEXT")
    private String figureStats;

    /** 取图任务状态（V82）：QUEUED 排队、RUNNING 正在取，空为没有任务；重启后把非空的重新排队 */
    @Column(name = "figure_task", length = 16)
    private String figureTask;

    /** v2.3.0：上次提取结构化条目的时间；为空表示还没提取（后台会补） */
    @Column(name = "entity_scanned_at")
    private java.time.LocalDateTime entityScannedAt;

    public java.time.LocalDateTime getEntityScannedAt() { return entityScannedAt; }
    public void setEntityScannedAt(java.time.LocalDateTime entityScannedAt) { this.entityScannedAt = entityScannedAt; }

    public String getFigureTask() { return figureTask; }
    public void setFigureTask(String figureTask) { this.figureTask = figureTask; }

    public String getFigureStats() { return figureStats; }
    public void setFigureStats(String figureStats) { this.figureStats = figureStats; }

    public String getFigureSkipStats() { return figureSkipStats; }
    public void setFigureSkipStats(String figureSkipStats) { this.figureSkipStats = figureSkipStats; }

    public String getChunkSettings() { return chunkSettings; }
    public void setChunkSettings(String chunkSettings) { this.chunkSettings = chunkSettings; }

    /** 列表展示用：切片数（含停用）和启用的切片数，不入库 */
    @jakarta.persistence.Transient
    private Long chunkCount;
    @jakarta.persistence.Transient
    private Long enabledChunkCount;

    /** 列表展示用：异步建索引实时进度（0–100），不入库 */
    @jakarta.persistence.Transient
    private Integer indexingPercent;
    @jakarta.persistence.Transient
    private String indexingStage;
    @jakarta.persistence.Transient
    private String indexingStageLabel;
    @jakarta.persistence.Transient
    private Integer indexingDone;
    @jakarta.persistence.Transient
    private Integer indexingTotal;

    public Long getChunkCount() { return chunkCount; }
    public void setChunkCount(Long chunkCount) { this.chunkCount = chunkCount; }
    public Long getEnabledChunkCount() { return enabledChunkCount; }
    public void setEnabledChunkCount(Long enabledChunkCount) { this.enabledChunkCount = enabledChunkCount; }

    public Integer getIndexingPercent() { return indexingPercent; }
    public void setIndexingPercent(Integer indexingPercent) { this.indexingPercent = indexingPercent; }
    public String getIndexingStage() { return indexingStage; }
    public void setIndexingStage(String indexingStage) { this.indexingStage = indexingStage; }
    public String getIndexingStageLabel() { return indexingStageLabel; }
    public void setIndexingStageLabel(String indexingStageLabel) { this.indexingStageLabel = indexingStageLabel; }
    public Integer getIndexingDone() { return indexingDone; }
    public void setIndexingDone(Integer indexingDone) { this.indexingDone = indexingDone; }
    public Integer getIndexingTotal() { return indexingTotal; }
    public void setIndexingTotal(Integer indexingTotal) { this.indexingTotal = indexingTotal; }

    private Boolean enabled = true;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    @PrePersist
    public void prePersist() {
        if (this.id == null || this.id.isBlank()) {
            this.id = "doc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        if (this.fileSize == null) {
            this.fileSize = 0L;
        }
        if (this.wordCount == null) {
            this.wordCount = 0L;
        }
        if (this.tokenCount == null) {
            this.tokenCount = 0L;
        }
        if (this.indexingStatus == null) {
            this.indexingStatus = "waiting";
        }
        if (this.enabled == null) {
            this.enabled = true;
        }
        LocalDateTime now = LocalDateTime.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    public void preUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    public KnowledgeDocument() {
    }

    public KnowledgeDocument(String knowledgeBaseId, String externalDocId, String name, String extension, Long fileSize) {
        this.knowledgeBaseId = knowledgeBaseId;
        this.externalDocId = externalDocId;
        this.name = name;
        this.extension = extension;
        this.fileSize = fileSize;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getKnowledgeBaseId() {
        return knowledgeBaseId;
    }

    public void setKnowledgeBaseId(String knowledgeBaseId) {
        this.knowledgeBaseId = knowledgeBaseId;
    }

    public String getExternalDocId() {
        return externalDocId;
    }

    public void setExternalDocId(String externalDocId) {
        this.externalDocId = externalDocId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getExtension() {
        return extension;
    }

    public void setExtension(String extension) {
        this.extension = extension;
    }

    public Long getFileSize() {
        return fileSize;
    }

    public void setFileSize(Long fileSize) {
        this.fileSize = fileSize;
    }

    public Long getWordCount() {
        return wordCount;
    }

    public void setWordCount(Long wordCount) {
        this.wordCount = wordCount;
    }

    public Long getTokenCount() {
        return tokenCount;
    }

    public void setTokenCount(Long tokenCount) {
        this.tokenCount = tokenCount;
    }

    public String getIndexingStatus() {
        return indexingStatus;
    }

    public void setIndexingStatus(String indexingStatus) {
        this.indexingStatus = indexingStatus;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getCurrentRevisionId() {
        return currentRevisionId;
    }

    public void setCurrentRevisionId(String currentRevisionId) {
        this.currentRevisionId = currentRevisionId;
    }

    public String getSha256() {
        return sha256;
    }

    public void setSha256(String sha256) {
        this.sha256 = sha256;
    }

    public String getObjectKey() {
        return objectKey;
    }

    public void setObjectKey(String objectKey) {
        this.objectKey = objectKey;
    }

    public String getFileFormat() {
        return fileFormat;
    }

    public void setFileFormat(String fileFormat) {
        this.fileFormat = fileFormat;
    }

    public String getParserType() {
        return parserType != null ? parserType : "DIRECT";
    }

    public void setParserType(String parserType) {
        this.parserType = parserType;
    }

    public Boolean getIsScanned() {
        return Boolean.TRUE.equals(isScanned);
    }

    public void setIsScanned(Boolean isScanned) {
        this.isScanned = isScanned;
    }
}
