package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * M4 跨模态检索：一张图的图片向量（多模态向量模型算出，float32 小端序，已归一化）。
 * model_fp 是模型指纹（接口地址、格式、模型名），换了图片向量模型时旧向量自动不用；
 * figure_sha 是算向量时图片的内容指纹，图片内容变了就重算。
 */
@Entity
@Table(name = "knowledge_figure_vectors")
public class KnowledgeFigureVector {

    @Id
    @Column(name = "figure_id", length = 64)
    private String figureId;

    @Column(name = "knowledge_base_id", nullable = false, length = 64)
    private String knowledgeBaseId;

    @Column(name = "model_fp", nullable = false, length = 64)
    private String modelFp;

    @Column(name = "figure_sha", length = 64)
    private String figureSha;

    @Column(nullable = false)
    private Integer dimension;

    @Column(nullable = false, columnDefinition = "BYTEA")
    private byte[] vector;

    private LocalDateTime createdAt;

    @PrePersist
    public void prePersist() {
        createdAt = LocalDateTime.now();
    }

    public KnowledgeFigureVector() {
    }

    public KnowledgeFigureVector(String figureId, String knowledgeBaseId, String modelFp, String figureSha, byte[] vector,
                                 int dimension) {
        this.figureId = figureId;
        this.knowledgeBaseId = knowledgeBaseId;
        this.modelFp = modelFp;
        this.figureSha = figureSha;
        this.vector = vector;
        this.dimension = dimension;
    }

    public String getFigureId() { return figureId; }
    public String getKnowledgeBaseId() { return knowledgeBaseId; }
    public String getModelFp() { return modelFp; }
    public String getFigureSha() { return figureSha; }
    public Integer getDimension() { return dimension; }
    public byte[] getVector() { return vector; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
