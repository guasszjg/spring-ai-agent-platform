package com.shimeta.model;

import com.shimeta.config.StringListJsonConverter;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.UniqueConstraint;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "client_credentials", uniqueConstraints = {
        @UniqueConstraint(name = "uk_client_owner_type_hash", columnNames = {"owner_id", "client_type", "client_id_hash"})
})
public class ClientCredential {

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "owner_id", nullable = false, length = 64)
    private String ownerId;

    @Transient
    private String ownerUsername;

    @Column(name = "client_type", nullable = false, length = 32)
    private String clientType;

    @Column(name = "client_id", nullable = false, length = 191)
    private String clientId;

    @Column(name = "client_id_hash", nullable = false, length = 128)
    private String clientIdHash;

    @Column(length = 191)
    private String label;

    @Convert(converter = StringListJsonConverter.class)
    @Column(name = "agent_scope", columnDefinition = "TEXT")
    private List<String> agentScope = new ArrayList<>();

    @Column(name = "rate_limit_rpm")
    private Integer rateLimitRpm;

    @Column(name = "daily_token_quota")
    private Long dailyTokenQuota;

    /** 设备管控：单次输入最大字符数，为空跟随护栏策略 */
    @Column(name = "max_input_chars")
    private Integer maxInputChars;

    /** 设备管控：允许调用时段 HH:mm-HH:mm，为空不限；和护栏策略的时段同时生效 */
    @Column(name = "allowed_hours", length = 32)
    private String allowedHours;

    /** 设备管控：累计对话次数上限，为空不限 */
    @Column(name = "chat_call_limit")
    private Long chatCallLimit;

    /**
     * 已用对话次数。只由 {@code ClientCredentialRepository} 的计数语句原子增减，实体保存时不写这一列，
     * 避免鉴权时更新「最近活跃」把并发请求刚加上的次数覆盖掉
     */
    @Column(name = "chat_calls_used", insertable = false, updatable = false)
    private Long chatCallsUsed;

    @Column(name = "chat_calls_reset_at", insertable = false, updatable = false)
    private LocalDateTime chatCallsResetAt;

    /** 设备管控：每日对话次数上限，为空不限；和总次数上限同时生效 */
    @Column(name = "chat_daily_limit")
    private Long chatDailyLimit;

    /** chatDailyDate 当天的已用次数，同样只由计数语句原子增减 */
    @Column(name = "chat_daily_used", insertable = false, updatable = false)
    private Long chatDailyUsed;

    @Column(name = "chat_daily_date", insertable = false, updatable = false)
    private java.time.LocalDate chatDailyDate;

    /** 设备管控：联网搜索总次数上限 / 每日上限，为空不限；已用次数同样只由计数语句原子增减 */
    @Column(name = "web_search_limit")
    private Long webSearchLimit;

    @Column(name = "web_search_used", insertable = false, updatable = false)
    private Long webSearchUsed;

    @Column(name = "web_search_reset_at", insertable = false, updatable = false)
    private LocalDateTime webSearchResetAt;

    @Column(name = "web_search_daily_limit")
    private Long webSearchDailyLimit;

    @Column(name = "web_search_daily_used", insertable = false, updatable = false)
    private Long webSearchDailyUsed;

    @Column(name = "web_search_daily_date", insertable = false, updatable = false)
    private java.time.LocalDate webSearchDailyDate;

    @Column(length = 16)
    private String status = "ACTIVE";

    @Column(name = "expires_at")
    private LocalDateTime expiresAt;

    @Column(name = "first_seen_at")
    private LocalDateTime firstSeenAt;

    @Column(name = "last_seen_at")
    private LocalDateTime lastSeenAt;

    @Column(name = "last_seen_ip", length = 64)
    private String lastSeenIp;

    @Column(columnDefinition = "TEXT")
    private String attributes;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @PrePersist
    public void onCreate() {
        if (id == null || id.isBlank()) {
            id = "cli-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) createdAt = now;
        updatedAt = now;
        if (status == null) status = "ACTIVE";
        if (firstSeenAt == null) firstSeenAt = now;
    }

    @PreUpdate
    public void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getOwnerId() { return ownerId; }
    public void setOwnerId(String ownerId) { this.ownerId = ownerId; }
    public String getOwnerUsername() { return ownerUsername; }
    public void setOwnerUsername(String ownerUsername) { this.ownerUsername = ownerUsername; }
    public String getClientType() { return clientType; }
    public void setClientType(String clientType) { this.clientType = clientType; }
    public String getClientId() { return clientId; }
    public void setClientId(String clientId) { this.clientId = clientId; }
    public String getClientIdHash() { return clientIdHash; }
    public void setClientIdHash(String clientIdHash) { this.clientIdHash = clientIdHash; }
    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }
    public List<String> getAgentScope() { return agentScope != null ? agentScope : new ArrayList<>(); }
    public void setAgentScope(List<String> agentScope) { this.agentScope = agentScope != null ? agentScope : new ArrayList<>(); }
    public Integer getRateLimitRpm() { return rateLimitRpm; }
    public void setRateLimitRpm(Integer rateLimitRpm) { this.rateLimitRpm = rateLimitRpm; }
    public Long getDailyTokenQuota() { return dailyTokenQuota; }
    public void setDailyTokenQuota(Long dailyTokenQuota) { this.dailyTokenQuota = dailyTokenQuota; }
    public Integer getMaxInputChars() { return maxInputChars; }
    public void setMaxInputChars(Integer maxInputChars) { this.maxInputChars = maxInputChars; }
    public String getAllowedHours() { return allowedHours; }
    public void setAllowedHours(String allowedHours) { this.allowedHours = allowedHours; }
    public Long getChatCallLimit() { return chatCallLimit; }
    public void setChatCallLimit(Long chatCallLimit) { this.chatCallLimit = chatCallLimit; }
    public Long getChatCallsUsed() { return chatCallsUsed != null ? chatCallsUsed : 0L; }
    public void setChatCallsUsed(Long chatCallsUsed) { this.chatCallsUsed = chatCallsUsed; }
    public LocalDateTime getChatCallsResetAt() { return chatCallsResetAt; }
    public void setChatCallsResetAt(LocalDateTime chatCallsResetAt) { this.chatCallsResetAt = chatCallsResetAt; }
    public Long getChatDailyLimit() { return chatDailyLimit; }
    public void setChatDailyLimit(Long chatDailyLimit) { this.chatDailyLimit = chatDailyLimit; }
    public Long getChatDailyUsed() { return chatDailyUsed != null ? chatDailyUsed : 0L; }
    public void setChatDailyUsed(Long chatDailyUsed) { this.chatDailyUsed = chatDailyUsed; }
    public java.time.LocalDate getChatDailyDate() { return chatDailyDate; }
    public void setChatDailyDate(java.time.LocalDate chatDailyDate) { this.chatDailyDate = chatDailyDate; }

    public Long getWebSearchLimit() { return webSearchLimit; }
    public void setWebSearchLimit(Long webSearchLimit) { this.webSearchLimit = webSearchLimit; }
    public Long getWebSearchUsed() { return webSearchUsed != null ? webSearchUsed : 0L; }
    public void setWebSearchUsed(Long webSearchUsed) { this.webSearchUsed = webSearchUsed; }
    public LocalDateTime getWebSearchResetAt() { return webSearchResetAt; }
    public void setWebSearchResetAt(LocalDateTime webSearchResetAt) { this.webSearchResetAt = webSearchResetAt; }
    public Long getWebSearchDailyLimit() { return webSearchDailyLimit; }
    public void setWebSearchDailyLimit(Long webSearchDailyLimit) { this.webSearchDailyLimit = webSearchDailyLimit; }
    public Long getWebSearchDailyUsed() { return webSearchDailyUsed != null ? webSearchDailyUsed : 0L; }
    public void setWebSearchDailyUsed(Long webSearchDailyUsed) { this.webSearchDailyUsed = webSearchDailyUsed; }
    public java.time.LocalDate getWebSearchDailyDate() { return webSearchDailyDate; }
    public void setWebSearchDailyDate(java.time.LocalDate webSearchDailyDate) { this.webSearchDailyDate = webSearchDailyDate; }

    /** 今天的已用联网搜索次数：计数日期不是今天时为 0 */
    public long getWebSearchToday() {
        return java.time.LocalDate.now().equals(webSearchDailyDate) ? getWebSearchDailyUsed() : 0L;
    }

    /** 今天的已用对话次数：计数日期不是今天时为 0（每天 00:00 自动重置，按服务器时区） */
    public long getChatCallsToday() {
        return java.time.LocalDate.now().equals(chatDailyDate) ? getChatDailyUsed() : 0L;
    }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }
    public LocalDateTime getFirstSeenAt() { return firstSeenAt; }
    public void setFirstSeenAt(LocalDateTime firstSeenAt) { this.firstSeenAt = firstSeenAt; }
    public LocalDateTime getLastSeenAt() { return lastSeenAt; }
    public void setLastSeenAt(LocalDateTime lastSeenAt) { this.lastSeenAt = lastSeenAt; }
    public String getLastSeenIp() { return lastSeenIp; }
    public void setLastSeenIp(String lastSeenIp) { this.lastSeenIp = lastSeenIp; }
    public String getAttributes() { return attributes; }
    public void setAttributes(String attributes) { this.attributes = attributes; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
