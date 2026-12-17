package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** 从文档提取出的问答对，待人工审核；通过后写入 FAQ */
@Entity
@Table(name = "knowledge_qa_candidates")
public class KnowledgeQaCandidate {

    public static final String PENDING = "PENDING";
    public static final String APPROVED = "APPROVED";
    public static final String REJECTED = "REJECTED";

    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "knowledge_base_id", nullable = false, length = 64)
    private String knowledgeBaseId;
    @Column(name = "document_id", nullable = false, length = 64)
    private String documentId;
    @Column(name = "job_id", nullable = false, length = 64)
    private String jobId;
    @Column(nullable = false, columnDefinition = "TEXT")
    private String question;
    @Column(nullable = false, columnDefinition = "TEXT")
    private String answer;
    /** 审核时配的图片地址（JSON 数组），通过时一起写入 FAQ */
    @Column(name = "image_urls", columnDefinition = "TEXT")
    private String imageUrls;
    @Column(name = "source_title", length = 500)
    private String sourceTitle;
    @Column(name = "source_excerpt", columnDefinition = "TEXT")
    private String sourceExcerpt;
    @Column(nullable = false, length = 16)
    private String status = PENDING;
    @Column(name = "duplicate_faq_id", length = 64)
    private String duplicateFaqId;
    @Column(name = "faq_id", length = 64)
    private String faqId;
    @Column(name = "reviewed_by", length = 64)
    private String reviewedBy;
    @Column(name = "reviewed_at")
    private LocalDateTime reviewedAt;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    void prePersist() {
        if (id == null || id.isBlank()) {
            id = "qac-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
        updatedAt = createdAt;
    }

    @PreUpdate
    void preUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getKnowledgeBaseId() { return knowledgeBaseId; }
    public void setKnowledgeBaseId(String knowledgeBaseId) { this.knowledgeBaseId = knowledgeBaseId; }
    public String getDocumentId() { return documentId; }
    public void setDocumentId(String documentId) { this.documentId = documentId; }
    public String getJobId() { return jobId; }
    public void setJobId(String jobId) { this.jobId = jobId; }
    public String getQuestion() { return question; }
    public void setQuestion(String question) { this.question = question; }
    public String getAnswer() { return answer; }
    public void setAnswer(String answer) { this.answer = answer; }
    public String getImageUrls() { return imageUrls; }
    public void setImageUrls(String imageUrls) { this.imageUrls = imageUrls; }
    public String getSourceTitle() { return sourceTitle; }
    public void setSourceTitle(String sourceTitle) { this.sourceTitle = sourceTitle; }
    public String getSourceExcerpt() { return sourceExcerpt; }
    public void setSourceExcerpt(String sourceExcerpt) { this.sourceExcerpt = sourceExcerpt; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getDuplicateFaqId() { return duplicateFaqId; }
    public void setDuplicateFaqId(String duplicateFaqId) { this.duplicateFaqId = duplicateFaqId; }
    public String getFaqId() { return faqId; }
    public void setFaqId(String faqId) { this.faqId = faqId; }
    public String getReviewedBy() { return reviewedBy; }
    public void setReviewedBy(String reviewedBy) { this.reviewedBy = reviewedBy; }
    public LocalDateTime getReviewedAt() { return reviewedAt; }
    public void setReviewedAt(LocalDateTime reviewedAt) { this.reviewedAt = reviewedAt; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
