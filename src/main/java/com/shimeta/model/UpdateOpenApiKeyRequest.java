package com.shimeta.model;

import java.util.List;

/** 更新已有开放凭证（保留原 Key 明文与哈希不变）；值为 null 的字段保持不变 */
public class UpdateOpenApiKeyRequest {
    private String name;
    private List<String> scopes;
    private List<String> agentScope;
    /** 0 表示取消限额（不限）；null 表示不修改 */
    private Long dailyTokenQuota;
    /** "keep" 或 null 表示不修改；"permanent" 表示永久有效；ISO 时间表示设置新到期时间 */
    private String expiresAt;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public List<String> getScopes() { return scopes; }
    public void setScopes(List<String> scopes) { this.scopes = scopes; }
    public List<String> getAgentScope() { return agentScope; }
    public void setAgentScope(List<String> agentScope) { this.agentScope = agentScope; }
    public Long getDailyTokenQuota() { return dailyTokenQuota; }
    public void setDailyTokenQuota(Long dailyTokenQuota) { this.dailyTokenQuota = dailyTokenQuota; }
    public String getExpiresAt() { return expiresAt; }
    public void setExpiresAt(String expiresAt) { this.expiresAt = expiresAt; }
    private List<String> workflowScope;
    public List<String> getWorkflowScope() { return workflowScope; }
    public void setWorkflowScope(List<String> workflowScope) { this.workflowScope = workflowScope; }
}
