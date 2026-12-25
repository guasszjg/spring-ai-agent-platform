package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** 图片识别结果缓存（V75）：同一张图 + 同一识别方式、模型、提示词版本只识别一次 */
@Entity
@Table(name = "knowledge_figure_recognitions")
public class KnowledgeFigureRecognition {

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 64)
    private String sha256;

    @Column(nullable = false, length = 16)
    private String recognizer;

    @Column(name = "recognizer_model", nullable = false, length = 200)
    private String recognizerModel;

    @Column(name = "prompt_version", nullable = false, length = 16)
    private String promptVersion;

    @Column(name = "recognized_text", columnDefinition = "TEXT")
    private String recognizedText;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(nullable = false)
    private Integer tokens = 0;

    private LocalDateTime createdAt;

    @PrePersist
    public void prePersist() {
        if (id == null || id.isBlank()) {
            id = UUID.randomUUID().toString();
        }
        createdAt = LocalDateTime.now();
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getSha256() { return sha256; }
    public void setSha256(String sha256) { this.sha256 = sha256; }
    public String getRecognizer() { return recognizer; }
    public void setRecognizer(String recognizer) { this.recognizer = recognizer; }
    public String getRecognizerModel() { return recognizerModel; }
    public void setRecognizerModel(String recognizerModel) { this.recognizerModel = recognizerModel; }
    public String getPromptVersion() { return promptVersion; }
    public void setPromptVersion(String promptVersion) { this.promptVersion = promptVersion; }
    public String getRecognizedText() { return recognizedText; }
    public void setRecognizedText(String recognizedText) { this.recognizedText = recognizedText; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public Integer getTokens() { return tokens; }
    public void setTokens(Integer tokens) { this.tokens = tokens; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
