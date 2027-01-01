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
 * 结构化条目（v2.3.0）：从文档里「【名称】分类：…；位置：…」这类固定格式的记录解析出来的一条，
 * 例如一家商户、一个设备型号。用于「有哪些」「多少家」这类枚举、统计问题，以及核对回答里的名称是否在资料里。
 */
@Entity
@Table(name = "knowledge_entities")
public class KnowledgeEntity {

    public static final String ACTIVE = "ACTIVE";
    public static final String DISABLED = "DISABLED";

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "knowledge_base_id", nullable = false, length = 64)
    private String knowledgeBaseId;

    /** 来源文档（KnowledgeDocument.id） */
    @Column(name = "document_id", length = 64)
    private String documentId;

    @Column(nullable = false, length = 200)
    private String name;

    /** 去重用：小写、去掉空白和常见标点 */
    @Column(name = "name_key", nullable = false, length = 200)
    private String nameKey;

    @Column(length = 200)
    private String category;

    /** 全部字段，JSON 对象（字段名 → 值），按原文顺序 */
    @Column(columnDefinition = "TEXT")
    private String attributes;

    /** 别名，JSON 数组（v4.0，V102）；null 表示还没补算 */
    @Column(columnDefinition = "TEXT")
    private String aliases;

    @Column(nullable = false, length = 16)
    private String source = "PARSE";

    @Column(nullable = false, length = 16)
    private String status = ACTIVE;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    @PrePersist
    public void prePersist() {
        if (id == null || id.isBlank()) {
            id = "ent-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        createdAt = LocalDateTime.now();
        updatedAt = createdAt;
    }

    @PreUpdate
    public void preUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getKnowledgeBaseId() { return knowledgeBaseId; }
    public void setKnowledgeBaseId(String knowledgeBaseId) { this.knowledgeBaseId = knowledgeBaseId; }
    public String getDocumentId() { return documentId; }
    public void setDocumentId(String documentId) { this.documentId = documentId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getNameKey() { return nameKey; }
    public void setNameKey(String nameKey) { this.nameKey = nameKey; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public String getAttributes() { return attributes; }
    public void setAttributes(String attributes) { this.attributes = attributes; }
    public String getAliases() { return aliases; }
    public void setAliases(String aliases) { this.aliases = aliases; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
}
