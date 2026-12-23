package com.shimeta.model;

import com.shimeta.config.StringListJsonConverter;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 智能体第三方发布渠道（飞书、钉钉、企业微信、微信个人号桥接、微信公众号）。
 * 统一绑定托管 OpenApiKey 走 OpenChatService，复用平台安全护栏、知识库、记忆与用量审计链路。
 */
@Entity
@Table(name = "agent_publish_channels")
public class AgentPublishChannel {

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_DISABLED = "DISABLED";

    public static final String TRIGGER_AT_ONLY = "AT_ONLY";
    public static final String TRIGGER_KEYWORD = "KEYWORD";
    public static final String TRIGGER_ALL = "ALL";

    public enum ChannelType {
        FEISHU("feishu", "飞书机器人"),
        DINGTALK("dingtalk", "钉钉机器人"),
        WECOM("wecom", "企业微信机器人"),
        WECHAT_PERSONAL("wechat-personal", "微信个人号"),
        WECHAT_MP("wechat-mp", "微信公众号"),
        QQ("qq", "QQ 机器人");

        private final String slug;
        private final String label;

        ChannelType(String slug, String label) {
            this.slug = slug;
            this.label = label;
        }

        public String slug() {
            return slug;
        }

        public String label() {
            return label;
        }

        public static ChannelType fromCode(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("请选择渠道类型");
            }
            String norm = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_');
            for (ChannelType t : values()) {
                if (t.name().equals(norm) || t.slug.equalsIgnoreCase(raw.trim())) {
                    return t;
                }
            }
            throw new IllegalArgumentException("不支持的发布渠道类型: " + raw);
        }
    }

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "agent_id", nullable = false, length = 64)
    private String agentId;

    @Column(name = "channel_type", nullable = false, length = 32)
    private String channelType;

    @Column(nullable = false, unique = true, length = 64)
    private String code;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(nullable = false, length = 16)
    private String status = STATUS_ACTIVE;

    @Column(name = "rpm_limit")
    private Integer rpmLimit;

    @Column(name = "max_tokens")
    private Long maxTokens;

    @Column(name = "daily_token_quota")
    private Long dailyTokenQuota;

    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    @Column(name = "trigger_mode", nullable = false, length = 16)
    private String triggerMode = TRIGGER_AT_ONLY;

    @Convert(converter = StringListJsonConverter.class)
    @Column(name = "trigger_keywords", columnDefinition = "TEXT")
    private List<String> triggerKeywords = new ArrayList<>();

    @Column(name = "welcome_message", columnDefinition = "TEXT")
    private String welcomeMessage;

    @Column(name = "fallback_message", columnDefinition = "TEXT")
    private String fallbackMessage;

    @Column(name = "fixed_inputs", columnDefinition = "TEXT")
    private String fixedInputs;

    /** 非敏感平台参数 JSON（如 appId / clientId / corpId / agentId / replyWebhookUrl） */
    @Column(name = "config_json", columnDefinition = "TEXT")
    private String configJson;

    /** 敏感凭据 JSON 的 AES-GCM 密文（SecretCrypto） */
    @Column(name = "secrets_cipher", columnDefinition = "TEXT")
    private String secretsCipher;

    @Column(name = "api_key_id", length = 64)
    private String apiKeyId;

    @Column(name = "message_count", nullable = false)
    private long messageCount;

    @Column(name = "token_count", nullable = false)
    private long tokenCount;

    @Column(name = "daily_token_used", nullable = false)
    private long dailyTokenUsed;

    @Column(name = "daily_token_date")
    private LocalDate dailyTokenDate;

    @Column(name = "last_used_at")
    private LocalDateTime lastUsedAt;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "last_error_at")
    private LocalDateTime lastErrorAt;

    @Column(name = "created_by", length = 64)
    private String createdBy;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public boolean isExpired(LocalDateTime now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }

    public boolean totalTokensExhausted() {
        return maxTokens != null && maxTokens > 0 && tokenCount >= maxTokens;
    }

    public long todayTokensUsed(LocalDate today) {
        return dailyTokenDate != null && dailyTokenDate.equals(today) ? dailyTokenUsed : 0L;
    }

    public boolean dailyTokensExhausted(LocalDate today) {
        return dailyTokenQuota != null && dailyTokenQuota > 0 && todayTokensUsed(today) >= dailyTokenQuota;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getAgentId() { return agentId; }
    public void setAgentId(String agentId) { this.agentId = agentId; }
    public String getChannelType() { return channelType; }
    public void setChannelType(String channelType) { this.channelType = channelType; }
    public String getCode() { return code; }
    public void setCode(String code) { this.code = code; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Integer getRpmLimit() { return rpmLimit; }
    public void setRpmLimit(Integer rpmLimit) { this.rpmLimit = rpmLimit; }
    public Long getMaxTokens() { return maxTokens; }
    public void setMaxTokens(Long maxTokens) { this.maxTokens = maxTokens; }
    public Long getDailyTokenQuota() { return dailyTokenQuota; }
    public void setDailyTokenQuota(Long dailyTokenQuota) { this.dailyTokenQuota = dailyTokenQuota; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }
    public String getTriggerMode() { return triggerMode; }
    public void setTriggerMode(String triggerMode) { this.triggerMode = triggerMode; }
    public List<String> getTriggerKeywords() { return triggerKeywords; }
    public void setTriggerKeywords(List<String> triggerKeywords) { this.triggerKeywords = triggerKeywords; }
    public String getWelcomeMessage() { return welcomeMessage; }
    public void setWelcomeMessage(String welcomeMessage) { this.welcomeMessage = welcomeMessage; }
    public String getFallbackMessage() { return fallbackMessage; }
    public void setFallbackMessage(String fallbackMessage) { this.fallbackMessage = fallbackMessage; }
    public String getFixedInputs() { return fixedInputs; }
    public void setFixedInputs(String fixedInputs) { this.fixedInputs = fixedInputs; }
    public String getConfigJson() { return configJson; }
    public void setConfigJson(String configJson) { this.configJson = configJson; }
    public String getSecretsCipher() { return secretsCipher; }
    public void setSecretsCipher(String secretsCipher) { this.secretsCipher = secretsCipher; }
    public String getApiKeyId() { return apiKeyId; }
    public void setApiKeyId(String apiKeyId) { this.apiKeyId = apiKeyId; }
    public long getMessageCount() { return messageCount; }
    public void setMessageCount(long messageCount) { this.messageCount = messageCount; }
    public long getTokenCount() { return tokenCount; }
    public void setTokenCount(long tokenCount) { this.tokenCount = tokenCount; }
    public long getDailyTokenUsed() { return dailyTokenUsed; }
    public void setDailyTokenUsed(long dailyTokenUsed) { this.dailyTokenUsed = dailyTokenUsed; }
    public LocalDate getDailyTokenDate() { return dailyTokenDate; }
    public void setDailyTokenDate(LocalDate dailyTokenDate) { this.dailyTokenDate = dailyTokenDate; }
    public LocalDateTime getLastUsedAt() { return lastUsedAt; }
    public void setLastUsedAt(LocalDateTime lastUsedAt) { this.lastUsedAt = lastUsedAt; }
    public String getLastError() { return lastError; }
    public void setLastError(String lastError) { this.lastError = lastError; }
    public LocalDateTime getLastErrorAt() { return lastErrorAt; }
    public void setLastErrorAt(LocalDateTime lastErrorAt) { this.lastErrorAt = lastErrorAt; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
