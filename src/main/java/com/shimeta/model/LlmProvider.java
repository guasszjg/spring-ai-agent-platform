package com.shimeta.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "llm_providers")
public class LlmProvider {

    @Id
    @Column(length = 64)
    private String id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private LlmProviderType vendor;

    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private LlmProtocolType protocol = LlmProtocolType.OPENAI;

    @Column(name = "custom_config", columnDefinition = "TEXT")
    private String customConfig;

    @Column(nullable = false, length = 120)
    private String name;

    @Column(length = 500)
    private String baseUrl;

    @JsonIgnore
    @Column(name = "api_key_encrypted", columnDefinition = "TEXT")
    private String apiKeyEncrypted;

    @Column(length = 120)
    private String defaultModel;

    @Column(columnDefinition = "TEXT")
    private String models;

    private Boolean enabled;
    private Boolean builtin;
    private Integer timeoutMs;
    private Integer maxRetries;

    /** 是否支持工具调用；为空时按协议和厂商推断，见 LlmGatewayService.supportsTools */
    @Column(name = "supports_tools")
    private Boolean supportsTools;

    /** 是否支持强制工具调用（tool_choice=required）；为空时按协议推断，见 LlmGatewayService.supportsToolChoiceRequired */
    @Column(name = "supports_tool_choice_required")
    private Boolean supportsToolChoiceRequired;

    /** 模型规模档位（SMALL_UNDER_7B / STANDARD_7B_PLUS）；为空时 Ollama 默认 SMALL_UNDER_7B，其余默认 STANDARD_7B_PLUS */
    @Column(name = "model_size_tier", length = 16)
    private String modelSizeTier;

    /** 上下文窗口（输入 + 输出的 token 上限）；为空表示不限制，平台按原来的方式拼装请求 */
    @Column(name = "context_window")
    private Integer contextWindow;

    /** 支持图片输入的模型（逗号分隔，须在模型列表里），图片识别用途只能选这些模型 */
    @jakarta.persistence.Column(columnDefinition = "TEXT")
    private String visionModels;

    /** 图片理解模型最近一次看图测试的结果（JSON：模型名小写 → status、message、latencyMs、at） */
    @jakarta.persistence.Column(columnDefinition = "TEXT")
    private String visionProbe;
    /** v4.0：模型能力检测结果（JSON：at、model、signature、items） */
    @jakarta.persistence.Column(columnDefinition = "TEXT")
    private String capabilityProbe;

    @Column(length = 500)
    private String remark;

    @Column(length = 32)
    private String lastProbeStatus;

    @Column(length = 500)
    private String lastProbeMessage;

    private LocalDateTime lastProbeAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public LlmProviderType getVendor() {
        return vendor;
    }

    public void setVendor(LlmProviderType vendor) {
        this.vendor = vendor;
    }

    public LlmProtocolType getProtocol() {
        return protocol != null ? protocol : LlmProtocolType.OPENAI;
    }

    public void setProtocol(LlmProtocolType protocol) {
        this.protocol = protocol;
    }

    public String getCustomConfig() {
        return customConfig;
    }

    public void setCustomConfig(String customConfig) {
        this.customConfig = customConfig;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getApiKeyEncrypted() {
        return apiKeyEncrypted;
    }

    public void setApiKeyEncrypted(String apiKeyEncrypted) {
        this.apiKeyEncrypted = apiKeyEncrypted;
    }

    public String getDefaultModel() {
        return defaultModel;
    }

    public void setDefaultModel(String defaultModel) {
        this.defaultModel = defaultModel;
    }

    public String getModels() {
        return models;
    }

    public void setModels(String models) {
        this.models = models;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Boolean getBuiltin() {
        return builtin;
    }

    public void setBuiltin(Boolean builtin) {
        this.builtin = builtin;
    }

    public Integer getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(Integer timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public Integer getMaxRetries() {
        return maxRetries;
    }

    public void setMaxRetries(Integer maxRetries) {
        this.maxRetries = maxRetries;
    }

    public Boolean getSupportsTools() {
        return supportsTools;
    }

    public void setSupportsTools(Boolean supportsTools) {
        this.supportsTools = supportsTools;
    }

    public Boolean getSupportsToolChoiceRequired() {
        return supportsToolChoiceRequired;
    }

    public void setSupportsToolChoiceRequired(Boolean supportsToolChoiceRequired) {
        this.supportsToolChoiceRequired = supportsToolChoiceRequired;
    }

    public String getModelSizeTier() {
        return modelSizeTier;
    }

    public void setModelSizeTier(String modelSizeTier) {
        this.modelSizeTier = modelSizeTier;
    }

    public String getCapabilityProbe() {
        return capabilityProbe;
    }

    public void setCapabilityProbe(String capabilityProbe) {
        this.capabilityProbe = capabilityProbe;
    }

    public String getVisionProbe() {
        return visionProbe;
    }

    public void setVisionProbe(String visionProbe) {
        this.visionProbe = visionProbe;
    }

    public String getVisionModels() {
        return visionModels;
    }

    public void setVisionModels(String visionModels) {
        this.visionModels = visionModels;
    }

    public Integer getContextWindow() {
        return contextWindow;
    }

    public void setContextWindow(Integer contextWindow) {
        this.contextWindow = contextWindow;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    public String getLastProbeStatus() {
        return lastProbeStatus;
    }

    public void setLastProbeStatus(String lastProbeStatus) {
        this.lastProbeStatus = lastProbeStatus;
    }

    public String getLastProbeMessage() {
        return lastProbeMessage;
    }

    public void setLastProbeMessage(String lastProbeMessage) {
        this.lastProbeMessage = lastProbeMessage;
    }

    public LocalDateTime getLastProbeAt() {
        return lastProbeAt;
    }

    public void setLastProbeAt(LocalDateTime lastProbeAt) {
        this.lastProbeAt = lastProbeAt;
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

    @PrePersist
    void onCreate() {
        if (id == null || id.isBlank()) {
            id = "llm-" + UUID.randomUUID().toString().substring(0, 8);
        }
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
        if (enabled == null) {
            enabled = false;
        }
        if (builtin == null) {
            builtin = false;
        }
        if (timeoutMs == null) {
            timeoutMs = 30000;
        }
        if (maxRetries == null) {
            maxRetries = 1;
        }
        if (protocol == null) {
            protocol = LlmProtocolType.OPENAI;
        }
        if (lastProbeStatus == null) {
            lastProbeStatus = "UNTESTED";
        }
    }

    @PostLoad
    void onLoad() {
        if (protocol == null) {
            protocol = LlmProtocolType.OPENAI;
        }
    }

    @PreUpdate
    void onUpdate() {
        if (protocol == null) {
            protocol = LlmProtocolType.OPENAI;
        }
        updatedAt = LocalDateTime.now();
    }
}
