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
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
