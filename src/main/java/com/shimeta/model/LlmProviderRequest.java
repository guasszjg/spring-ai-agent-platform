package com.shimeta.model;

public class LlmProviderRequest {
    private LlmProviderType vendor;
    private LlmProtocolType protocol;
    private String customConfig;
    private String name;
    private String baseUrl;
    private String apiKey;
    private String defaultModel;
    private String models;
    private Boolean enabled;
    private Integer timeoutMs;
    private Integer maxRetries;
    private Boolean supportsTools;
    private Boolean supportsToolChoiceRequired;
    private String modelSizeTier;
    private Integer contextWindow;
    /** 支持图片输入的模型，逗号或换行分隔；null 表示不改 */
    private String visionModels;
    private String remark;

    public LlmProviderType getVendor() {
        return vendor;
    }

    public void setVendor(LlmProviderType vendor) {
        this.vendor = vendor;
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

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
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

    public LlmProtocolType getProtocol() {
        return protocol;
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
}
