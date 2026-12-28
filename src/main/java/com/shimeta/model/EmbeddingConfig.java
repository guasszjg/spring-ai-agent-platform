package com.shimeta.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 向量嵌入模型配置实体 (Embedding Configuration)
 */
@Entity
@Table(name = "embedding_configs")
public class EmbeddingConfig {

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 120)
    private String name;

    @Column(nullable = false, length = 32)
    private String provider = "OPENAI";

    @Column(length = 500)
    private String baseUrl;

    @JsonIgnore
    @Column(name = "api_key_encrypted", columnDefinition = "TEXT")
    private String apiKeyEncrypted;

    /** 自定义请求头（JSON 对象，整体加密存储），用于 app_id / device_mac 这类 Header 鉴权 */
    @JsonIgnore
    @Column(name = "custom_headers_encrypted", columnDefinition = "TEXT")
    private String customHeadersEncrypted;

    @Column(nullable = false, length = 120)
    private String modelName;

    private Integer dimension = 1024;

    private Boolean isActive = false;

    /** M4：模型能处理图片（多模态向量模型），能用作「图片向量」 */
    @Column(name = "image_input", nullable = false)
    private Boolean imageInput = false;

    /** 多模态请求格式：VLLM_CHAT / DASHSCOPE_MM / JINA；为空是 OpenAI 兼容的纯文字格式 */
    @Column(name = "request_format", length = 32)
    private String requestFormat;

    /** M4：当前用作「图片向量」的模型（最多一个，和文字生效的 isActive 分开） */
    @Column(name = "image_active", nullable = false)
    private Boolean imageActive = false;

    private Boolean enabled = true;

    @Column(length = 32)
    private String lastProbeStatus = "UNTESTED";

    @Column(length = 500)
    private String lastProbeMessage;

    private LocalDateTime lastProbeAt;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    @PrePersist
    public void prePersist() {
        if (id == null || id.isBlank()) {
            id = "emb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
        if (enabled == null) enabled = true;
        if (isActive == null) isActive = false;
        if (imageInput == null) imageInput = false;
        if (imageActive == null) imageActive = false;
        if (dimension == null || dimension <= 0) dimension = 1024;
        if (lastProbeStatus == null) lastProbeStatus = "UNTESTED";
    }

    @PreUpdate
    public void preUpdate() {
        updatedAt = LocalDateTime.now();
    }

    // Getters and Setters
    public String getCustomHeadersEncrypted() { return customHeadersEncrypted; }
    public void setCustomHeadersEncrypted(String customHeadersEncrypted) { this.customHeadersEncrypted = customHeadersEncrypted; }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

    public String getApiKeyEncrypted() { return apiKeyEncrypted; }
    public void setApiKeyEncrypted(String apiKeyEncrypted) { this.apiKeyEncrypted = apiKeyEncrypted; }

    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }

    public Integer getDimension() { return dimension; }
    public void setDimension(Integer dimension) { this.dimension = dimension; }

    public Boolean getIsActive() { return isActive; }
    public void setIsActive(Boolean isActive) { this.isActive = isActive; }

    public Boolean getImageInput() { return imageInput; }
    public void setImageInput(Boolean imageInput) { this.imageInput = imageInput; }

    public String getRequestFormat() { return requestFormat; }
    public void setRequestFormat(String requestFormat) { this.requestFormat = requestFormat; }

    public Boolean getImageActive() { return imageActive; }
    public void setImageActive(Boolean imageActive) { this.imageActive = imageActive; }

    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }

    public String getLastProbeStatus() { return lastProbeStatus; }
    public void setLastProbeStatus(String lastProbeStatus) { this.lastProbeStatus = lastProbeStatus; }

    public String getLastProbeMessage() { return lastProbeMessage; }
    public void setLastProbeMessage(String lastProbeMessage) { this.lastProbeMessage = lastProbeMessage; }

    public LocalDateTime getLastProbeAt() { return lastProbeAt; }
    public void setLastProbeAt(LocalDateTime lastProbeAt) { this.lastProbeAt = lastProbeAt; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
