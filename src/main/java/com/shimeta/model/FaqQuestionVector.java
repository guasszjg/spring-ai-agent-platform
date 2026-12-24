package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/**
 * FAQ 直答用的问题向量（只嵌入问题文本，不含答案）。按内容寻址：id = sha256(知识库 | 模型指纹 | 问题文本)，
 * 改问法只会产生新向量，不会覆盖别的问法；换模型时指纹不同，新旧向量不会混用。
 */
@Entity
@Table(name = "faq_question_vectors")
public class FaqQuestionVector {

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 64)
    private String knowledgeBaseId;

    @Column(name = "model_fp", nullable = false, length = 64)
    private String modelFp;

    @Column(nullable = false)
    private Integer dimension;

    /** float32 小端序，已归一化 */
    @Column(nullable = false, columnDefinition = "BYTEA")
    private byte[] vector;

    private LocalDateTime createdAt;

    @PrePersist
    public void prePersist() {
        createdAt = LocalDateTime.now();
    }

    public FaqQuestionVector() {
    }

    public FaqQuestionVector(String id, String knowledgeBaseId, String modelFp, int dimension, byte[] vector) {
        this.id = id;
        this.knowledgeBaseId = knowledgeBaseId;
        this.modelFp = modelFp;
        this.dimension = dimension;
        this.vector = vector;
    }

    public String getId() {
        return id;
    }

    public String getKnowledgeBaseId() {
        return knowledgeBaseId;
    }

    public String getModelFp() {
        return modelFp;
    }

    public Integer getDimension() {
        return dimension;
    }

    public byte[] getVector() {
        return vector;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }
}
