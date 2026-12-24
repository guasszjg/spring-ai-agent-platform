package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * FAQ 的相似问法（多问一答）。只关联 FAQ ID，答案、图片和视频永远从 FAQ 本身读取，改答案后所有问法一起生效。
 * strictKey 在同一知识库内唯一（数据库唯一索引），一个问法不能同时指向两条 FAQ。
 */
@Entity
@Table(name = "knowledge_faq_aliases")
public class KnowledgeFaqAlias {

    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_IMPORT = "IMPORT";
    public static final String STATUS_ACTIVE = "ACTIVE";

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 64)
    private String faqId;

    @Column(nullable = false, length = 64)
    private String knowledgeBaseId;

    @Column(nullable = false, length = 200)
    private String question;

    @Column(nullable = false, length = 400)
    private String strictKey;

    @Column(nullable = false, length = 16)
    private String source = SOURCE_MANUAL;

    @Column(nullable = false, length = 16)
    private String status = STATUS_ACTIVE;

    @Column(length = 64)
    private String createdBy;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    @PrePersist
    public void prePersist() {
        if (id == null || id.isBlank()) {
            id = "fqa-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        if (source == null || source.isBlank()) {
            source = SOURCE_MANUAL;
        }
        if (status == null || status.isBlank()) {
            status = STATUS_ACTIVE;
        }
        LocalDateTime now = LocalDateTime.now();
        createdAt = now;
        updatedAt = now;
    }

    @PreUpdate
    public void preUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public boolean active() {
        return STATUS_ACTIVE.equals(status);
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getFaqId() {
        return faqId;
    }

    public void setFaqId(String faqId) {
        this.faqId = faqId;
    }

    public String getKnowledgeBaseId() {
        return knowledgeBaseId;
    }

    public void setKnowledgeBaseId(String knowledgeBaseId) {
        this.knowledgeBaseId = knowledgeBaseId;
    }

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question;
    }

    public String getStrictKey() {
        return strictKey;
    }

    public void setStrictKey(String strictKey) {
        this.strictKey = strictKey;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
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

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
