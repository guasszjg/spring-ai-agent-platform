package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** 切片与图片的多对多关联（V75）。relation_type：CAPTION / OCR / VLM / MANUAL */
@Entity
@Table(name = "knowledge_chunk_figures")
public class KnowledgeChunkFigure {

    public static final String CAPTION = "CAPTION";
    public static final String OCR = "OCR";
    public static final String VLM = "VLM";
    public static final String MANUAL = "MANUAL";
    /** 按位置：图片紧前的正文在这个分块里 */
    public static final String POSITION = "POSITION";
    /** 视觉模型复核：位置拿不准时，模型看图从候选里选的一段 */
    public static final String VLM_REVIEW = "VLM_REVIEW";

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "chunk_id", nullable = false, length = 64)
    private String chunkId;

    @Column(name = "figure_id", nullable = false, length = 64)
    private String figureId;

    @Column(name = "relation_type", nullable = false, length = 16)
    private String relationType;

    @Column(name = "match_score")
    private Double matchScore;

    private LocalDateTime createdAt;

    /** 人工关联时分块正文的开头、结尾（去空白，各 60 字，V80）：分块重建后按它找回新分块 */
    @Column(name = "chunk_head", length = 80)
    private String chunkHead;

    @Column(name = "chunk_tail", length = 80)
    private String chunkTail;

    /** 谁、什么时候做的人工决定（V80） */
    @Column(name = "decided_by", length = 64)
    private String decidedBy;

    @Column(name = "decided_at")
    private LocalDateTime decidedAt;

    public KnowledgeChunkFigure() {
    }

    public KnowledgeChunkFigure(String chunkId, String figureId, String relationType, Double matchScore) {
        this.chunkId = chunkId;
        this.figureId = figureId;
        this.relationType = relationType;
        this.matchScore = matchScore;
    }

    @PrePersist
    public void prePersist() {
        if (id == null || id.isBlank()) {
            id = UUID.randomUUID().toString();
        }
        createdAt = LocalDateTime.now();
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getChunkId() { return chunkId; }
    public void setChunkId(String chunkId) { this.chunkId = chunkId; }
    public String getFigureId() { return figureId; }
    public void setFigureId(String figureId) { this.figureId = figureId; }
    public String getRelationType() { return relationType; }
    public void setRelationType(String relationType) { this.relationType = relationType; }
    public Double getMatchScore() { return matchScore; }
    public void setMatchScore(Double matchScore) { this.matchScore = matchScore; }
    public String getChunkHead() { return chunkHead; }
    public void setChunkHead(String chunkHead) { this.chunkHead = chunkHead; }
    public String getChunkTail() { return chunkTail; }
    public void setChunkTail(String chunkTail) { this.chunkTail = chunkTail; }
    public String getDecidedBy() { return decidedBy; }
    public void setDecidedBy(String decidedBy) { this.decidedBy = decidedBy; }
    public LocalDateTime getDecidedAt() { return decidedAt; }
    public void setDecidedAt(LocalDateTime decidedAt) { this.decidedAt = decidedAt; }

    /** 记下人工决定：分块正文快照和操作人 */
    public KnowledgeChunkFigure decided(String chunkContent, String by, LocalDateTime at) {
        String s = chunkContent == null ? "" : chunkContent.replaceAll("\\s+", "");
        this.chunkHead = s.isEmpty() ? null : s.substring(0, Math.min(60, s.length()));
        this.chunkTail = s.isEmpty() ? null : s.substring(Math.max(0, s.length() - 60));
        this.decidedBy = by;
        this.decidedAt = at;
        return this;
    }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
