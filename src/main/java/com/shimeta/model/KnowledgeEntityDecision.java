package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 结构化条目的人工决定：确认的标签（「火锅」）、排除的标签。按「名称 + 位置」对应条目，
 * 独立于自动提取结果保存，重新提取后仍然有效。
 */
@Entity
@Table(name = "knowledge_entity_decisions")
public class KnowledgeEntityDecision {

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "knowledge_base_id", nullable = false, length = 64)
    private String knowledgeBaseId;

    /** 条目键：名称键 + 「|」+ 位置（小写去空白） */
    @Column(name = "entity_key", nullable = false, length = 300)
    private String entityKey;

    @Column(name = "entity_name", length = 200)
    private String entityName;

    /** 确认的标签，逗号分隔 */
    @Column(columnDefinition = "TEXT")
    private String tags;

    /** 排除的标签，逗号分隔 */
    @Column(name = "excluded_tags", columnDefinition = "TEXT")
    private String excludedTags;

    @Column(length = 500)
    private String note;

    @Column(name = "decided_by", length = 64)
    private String decidedBy;

    @Column(name = "decided_at")
    private LocalDateTime decidedAt;

    @PrePersist
    public void prePersist() {
        if (id == null || id.isBlank()) {
            id = "ed-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
    }

    public String getId() { return id; }
    public String getKnowledgeBaseId() { return knowledgeBaseId; }
    public void setKnowledgeBaseId(String knowledgeBaseId) { this.knowledgeBaseId = knowledgeBaseId; }
    public String getEntityKey() { return entityKey; }
    public void setEntityKey(String entityKey) { this.entityKey = entityKey; }
    public String getEntityName() { return entityName; }
    public void setEntityName(String entityName) { this.entityName = entityName; }
    public String getTags() { return tags; }
    public void setTags(String tags) { this.tags = tags; }
    public String getExcludedTags() { return excludedTags; }
    public void setExcludedTags(String excludedTags) { this.excludedTags = excludedTags; }
    public String getNote() { return note; }
    public void setNote(String note) { this.note = note; }
    public String getDecidedBy() { return decidedBy; }
    public void setDecidedBy(String decidedBy) { this.decidedBy = decidedBy; }
    public LocalDateTime getDecidedAt() { return decidedAt; }
    public void setDecidedAt(LocalDateTime decidedAt) { this.decidedAt = decidedAt; }
}
