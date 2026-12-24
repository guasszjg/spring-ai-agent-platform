package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** AI 生成的待审核候选（v2.1.0 C）：通过后才生效，未审核的不参与检索、直答和导出 */
@Entity
@Table(name = "knowledge_gen_candidates")
public class KnowledgeGenCandidate {

    public static final String PENDING = "PENDING";
    public static final String APPROVED = "APPROVED";
    public static final String DISCARDED = "DISCARDED";

    @Id
    @Column(length = 64)
    private String id;

    @Column(length = 64)
    private String jobId;

    @Column(nullable = false, length = 64)
    private String knowledgeBaseId;

    @Column(nullable = false, length = 32)
    private String kind = KnowledgeGenJob.KIND_FAQ_ALIAS;

    @Column(nullable = false, length = 64)
    private String targetId;

    /** 生成时 FAQ「问题 + 答案」的摘要，审核时对比，变了要求重新核对 */
    @Column(length = 64)
    private String sourceHash;

    @Column(nullable = false, length = 200)
    private String text;

    @Column(nullable = false, length = 400)
    private String strictKey;

    @Column(nullable = false, length = 16)
    private String status = PENDING;

    /** 冲突或风险说明；有说明的候选不参加「全部通过」 */
    @Column(length = 300)
    private String note;

    /** 文档分块补充索引：所属文档 */
    @Column(length = 64)
    private String documentId;

    /** 文档分块补充索引：通过后生成的索引切片 ID */
    @Column(length = 64)
    private String indexChunkId;

    private LocalDateTime createdAt;

    public String getDocumentId() { return documentId; }
    public void setDocumentId(String documentId) { this.documentId = documentId; }
    public String getIndexChunkId() { return indexChunkId; }
    public void setIndexChunkId(String indexChunkId) { this.indexChunkId = indexChunkId; }

    @Column(length = 64)
    private String reviewedBy;

    private LocalDateTime reviewedAt;

    @PrePersist
    void prePersist() {
        if (id == null || id.isBlank()) {
            id = "gc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getJobId() { return jobId; }
    public void setJobId(String jobId) { this.jobId = jobId; }
    public String getKnowledgeBaseId() { return knowledgeBaseId; }
    public void setKnowledgeBaseId(String knowledgeBaseId) { this.knowledgeBaseId = knowledgeBaseId; }
    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }
    public String getTargetId() { return targetId; }
    public void setTargetId(String targetId) { this.targetId = targetId; }
    public String getSourceHash() { return sourceHash; }
    public void setSourceHash(String sourceHash) { this.sourceHash = sourceHash; }
    public String getText() { return text; }
    public void setText(String text) { this.text = text; }
    public String getStrictKey() { return strictKey; }
    public void setStrictKey(String strictKey) { this.strictKey = strictKey; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getNote() { return note; }
    public void setNote(String note) { this.note = note; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public String getReviewedBy() { return reviewedBy; }
    public void setReviewedBy(String reviewedBy) { this.reviewedBy = reviewedBy; }
    public LocalDateTime getReviewedAt() { return reviewedAt; }
    public void setReviewedAt(LocalDateTime reviewedAt) { this.reviewedAt = reviewedAt; }
}
