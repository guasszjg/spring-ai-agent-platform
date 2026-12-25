package com.shimeta.model;

import java.time.LocalDateTime;

public class ChatResponse {
    private String agentId;
    private String agentName;
    private String reply;
    private Long latencyMs;
    private String model;
    private Integer tokensUsed;
    private String conversationId;
    private String toolCalled;
    private com.shimeta.mcp.NavigationTurn.MapCard navigation;
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public com.shimeta.mcp.NavigationTurn.MapCard getNavigation() { return navigation; }
    public void setNavigation(com.shimeta.mcp.NavigationTurn.MapCard navigation) { this.navigation = navigation; }
    private Boolean degraded;
    private String source;
    private LocalDateTime timestamp;
    /** 命中的 FAQ 回答附图（相对地址，如 /uploads/knowledge/xxx.png），没有时为空列表 */
    private java.util.List<String> images = java.util.List.of();
    /** 命中的 FAQ 回答视频（相对地址或外部视频链接），没有时为空列表 */
    private java.util.List<String> videos = java.util.List.of();
    private Integer promptTokens;
    /** 输入 Token 中命中提示词缓存的部分；通道不返回时为 0 */
    private Integer cachedPromptTokens;
    private Integer completionTokens;
    /** 本次主通道失败、改由备用通道回答时，主通道的名称；正常时为 null */
    private String failoverFrom;
    /** 本次对话模型加载了哪些技能 */
    private java.util.List<String> skillsLoaded = java.util.List.of();
    /** 模型自主检索时，本次回答检索知识库用的查询词 */
    private java.util.List<String> knowledgeSearches = java.util.List.of();
    /** 本次问答的调用链路详情（仅调试接口返回，不暴露给外部开放接口） */
    private com.shimeta.trace.ChatTrace trace;

    public java.util.List<String> getKnowledgeSearches() {
        return knowledgeSearches;
    }

    public void setKnowledgeSearches(java.util.List<String> knowledgeSearches) {
        this.knowledgeSearches = knowledgeSearches == null ? java.util.List.of() : knowledgeSearches;
    }

    public java.util.List<String> getSkillsLoaded() {
        return skillsLoaded;
    }

    public void setSkillsLoaded(java.util.List<String> skillsLoaded) {
        this.skillsLoaded = skillsLoaded == null ? java.util.List.of() : skillsLoaded;
    }

    public ChatResponse() {
        this.timestamp = LocalDateTime.now();
    }

    public ChatResponse(String agentId, String agentName, String reply, Long latencyMs, String model, Integer tokensUsed) {
        this.agentId = agentId;
        this.agentName = agentName;
        this.reply = reply;
        this.latencyMs = latencyMs;
        this.model = model;
        this.tokensUsed = tokensUsed;
        this.timestamp = LocalDateTime.now();
    }

    public Integer getCachedPromptTokens() {
        return cachedPromptTokens;
    }

    public void setCachedPromptTokens(Integer cachedPromptTokens) {
        this.cachedPromptTokens = cachedPromptTokens;
    }

    public Integer getPromptTokens() {
        return promptTokens;
    }

    public void setPromptTokens(Integer promptTokens) {
        this.promptTokens = promptTokens;
    }

    public Integer getCompletionTokens() {
        return completionTokens;
    }

    public void setCompletionTokens(Integer completionTokens) {
        this.completionTokens = completionTokens;
    }

    /** 本次实际使用的主通道名称 */
    private String channel;
    /** 智能体选的通道不能用、已改用平台默认时的说明 */
    private String routeNotice;
    /** FAQ 直答命中时的 FAQ ID；模型回答时为空 */
    private String faqId;
    /** FAQ 直答的匹配方式：exact（问题相同）/ vector（向量相似度） */
    private String faqMatch;
    /** FAQ 直答向量匹配的相似度；精确匹配为 1.0 */
    private Double faqSimilarity;

    public String getFaqId() {
        return faqId;
    }

    public void setFaqId(String faqId) {
        this.faqId = faqId;
    }

    public String getFaqMatch() {
        return faqMatch;
    }

    public void setFaqMatch(String faqMatch) {
        this.faqMatch = faqMatch;
    }

    public Double getFaqSimilarity() {
        return faqSimilarity;
    }

    public void setFaqSimilarity(Double faqSimilarity) {
        this.faqSimilarity = faqSimilarity;
    }

    public String getChannel() {
        return channel;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public String getRouteNotice() {
        return routeNotice;
    }

    public void setRouteNotice(String routeNotice) {
        this.routeNotice = routeNotice;
    }

    public String getFailoverFrom() {
        return failoverFrom;
    }

    public void setFailoverFrom(String failoverFrom) {
        this.failoverFrom = failoverFrom;
    }

    public String getAgentId() {
        return agentId;
    }

    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    public String getAgentName() {
        return agentName;
    }

    public void setAgentName(String agentName) {
        this.agentName = agentName;
    }

    public String getReply() {
        return reply;
    }

    public void setReply(String reply) {
        this.reply = reply;
    }

    public Long getLatencyMs() {
        return latencyMs;
    }

    public void setLatencyMs(Long latencyMs) {
        this.latencyMs = latencyMs;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public Integer getTokensUsed() {
        return tokensUsed;
    }

    public void setTokensUsed(Integer tokensUsed) {
        this.tokensUsed = tokensUsed;
    }

    public String getConversationId() {
        return conversationId;
    }

    public void setConversationId(String conversationId) {
        this.conversationId = conversationId;
    }

    public String getToolCalled() {
        return toolCalled;
    }

    public void setToolCalled(String toolCalled) {
        this.toolCalled = toolCalled;
    }

    public Boolean getDegraded() {
        return degraded;
    }

    public void setDegraded(Boolean degraded) {
        this.degraded = degraded;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public LocalDateTime getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(LocalDateTime timestamp) {
        this.timestamp = timestamp;
    }

    public java.util.List<String> getImages() {
        return images;
    }

    public void setImages(java.util.List<String> images) {
        this.images = images == null ? java.util.List.of() : images;
    }

    public java.util.List<String> getVideos() {
        return videos;
    }

    public void setVideos(java.util.List<String> videos) {
        this.videos = videos == null ? java.util.List.of() : videos;
    }

    /** 图文知识库：参考图片（来自检索到的原文），地址带签名和有效期。没有时为空数组 */
    private java.util.List<ChatAttachment> attachments = java.util.List.of();

    public java.util.List<ChatAttachment> getAttachments() {
        return attachments;
    }

    public void setAttachments(java.util.List<ChatAttachment> attachments) {
        this.attachments = attachments == null ? java.util.List.of() : attachments;
    }

    public com.shimeta.trace.ChatTrace getTrace() {
        return trace;
    }

    public void setTrace(com.shimeta.trace.ChatTrace trace) {
        this.trace = trace;
    }
}
