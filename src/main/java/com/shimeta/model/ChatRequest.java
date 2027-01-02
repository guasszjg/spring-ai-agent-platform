package com.shimeta.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

public class ChatRequest {
    private String agentId;
    private String message;
    private List<ChatMessage> history;
    private ChatGeneration generation;
    private String prompt;
    private String conversationId;
    private String account;
    private List<String> enabledTools;
    private java.util.Map<String, Object> toolConfigs;
    /** 本轮对话的自定义提示词变量值（key -> value），未传的变量按默认值回退 */
    private java.util.Map<String, Object> inputs;
    /** 是否采集调用链路详情：调试页默认开启（可由前端关闭），开放接口按平台开关决定（默认关闭） */
    private Boolean traceEnabled;

    // 只由开放对话服务在校验权限后设置。
    @JsonIgnore
    private List<String> knowledgeBaseOverride;

    @JsonIgnore
    public List<String> getKnowledgeBaseOverride() {
        return knowledgeBaseOverride;
    }

    @JsonIgnore
    public void setKnowledgeBaseOverride(List<String> knowledgeBaseOverride) {
        this.knowledgeBaseOverride = knowledgeBaseOverride == null ? null : List.copyOf(knowledgeBaseOverride);
    }

    public ChatRequest() {
    }

    public String getAgentId() {
        return agentId;
    }

    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public List<ChatMessage> getHistory() {
        return history;
    }

    public void setHistory(List<ChatMessage> history) {
        this.history = history;
    }

    public ChatGeneration getGeneration() {
        return generation;
    }

    public void setGeneration(ChatGeneration generation) {
        this.generation = generation;
    }

    public String getPrompt() {
        return prompt;
    }

    public void setPrompt(String prompt) {
        this.prompt = prompt;
    }

    public String getConversationId() {
        return conversationId;
    }

    public void setConversationId(String conversationId) {
        this.conversationId = conversationId;
    }

    /**
     * 服务端预先分配的新会话 ID（开放接口流式输出需要在第一段内容里就带上会话 ID）。
     * 只由服务端设置，不接受客户端传入；conversationId 指向已有会话时不使用。
     */
    /** 本次对话的联网搜索次数控制（接入终端设备管控），只在服务端设置，不接受请求传入 */
    @JsonIgnore
    private transient com.shimeta.tool.WebSearchQuota webSearchQuota;

    @JsonIgnore
    public com.shimeta.tool.WebSearchQuota getWebSearchQuota() {
        return webSearchQuota;
    }

    @JsonIgnore
    public void setWebSearchQuota(com.shimeta.tool.WebSearchQuota webSearchQuota) {
        this.webSearchQuota = webSearchQuota;
    }

    @JsonIgnore
    private transient String newConversationId;

    @JsonIgnore
    private transient com.shimeta.mcp.NavigationTurn.Binding navigationBinding;

    @JsonIgnore
    public com.shimeta.mcp.NavigationTurn.Binding getNavigationBinding() { return navigationBinding; }

    @JsonIgnore
    public void setNavigationBinding(com.shimeta.mcp.NavigationTurn.Binding binding) { navigationBinding = binding; }
    /** 本轮提示词由开放接口 system_prompt 传入（只在服务端设置），用于「传入提示词时不直答」 */
    @JsonIgnore
    private transient boolean promptOverridden;
    /** 智能体问答评测（v2.2 F）：不写会话、不计调用统计、不触发记忆压缩，回答只交给评测记录 */
    private transient boolean evaluation;
    /** 运营看板用的渠道：api（开放接口）、share（分享链接）、im（第三方机器人）、debug（管理端调试，默认） */
    private transient String channel;
    /** 本轮 FAQ 直答的决策，由对话服务填写 */
    private transient FaqDecision faqDecision;
    /** 本轮实际使用的知识库，由对话服务填写 */
    private transient List<String> effectiveKnowledgeBaseIds;

    public String getChannel() {
        return channel;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public FaqDecision getFaqDecision() {
        return faqDecision;
    }

    public void setFaqDecision(FaqDecision faqDecision) {
        this.faqDecision = faqDecision;
    }

    public List<String> getEffectiveKnowledgeBaseIds() {
        return effectiveKnowledgeBaseIds;
    }

    public void setEffectiveKnowledgeBaseIds(List<String> effectiveKnowledgeBaseIds) {
        this.effectiveKnowledgeBaseIds = effectiveKnowledgeBaseIds;
    }

    public boolean isEvaluation() {
        return evaluation;
    }

    public void setEvaluation(boolean evaluation) {
        this.evaluation = evaluation;
    }

    @JsonIgnore
    public boolean isPromptOverridden() {
        return promptOverridden;
    }

    @JsonIgnore
    public void setPromptOverridden(boolean promptOverridden) {
        this.promptOverridden = promptOverridden;
    }

    @JsonIgnore
    public String getNewConversationId() {
        return newConversationId;
    }

    @JsonIgnore
    public void setNewConversationId(String newConversationId) {
        this.newConversationId = newConversationId;
    }

    public String getAccount() {
        return account;
    }

    public void setAccount(String account) {
        this.account = account;
    }

    public List<String> getEnabledTools() {
        return enabledTools;
    }

    public void setEnabledTools(List<String> enabledTools) {
        this.enabledTools = enabledTools;
    }

    /**
     * 调试页本窗口的通道选择（未发布的草稿），只对这次请求生效；为空时用智能体已发布的设置。
     * 只有控制台调试接口接收，开放接口自己构造请求，不会带它
     */
    private AgentRouteChoice routeDraft;

    public AgentRouteChoice getRouteDraft() {
        return routeDraft;
    }

    public void setRouteDraft(AgentRouteChoice routeDraft) {
        this.routeDraft = routeDraft;
    }

    /**
     * 调试页本窗口的「FAQ 优先直答」草稿：只随调试请求发送，发布后才写入智能体。
     * 只有控制台调试接口接收，开放接口自己构造请求，不会带它
     */
    private FaqDirectSettings faqDirectDraft;

    public FaqDirectSettings getFaqDirectDraft() {
        return faqDirectDraft;
    }

    public void setFaqDirectDraft(FaqDirectSettings faqDirectDraft) {
        this.faqDirectDraft = faqDirectDraft;
    }

    /**
     * 以下为调试页本窗口的其余草稿配置：只随控制台调试请求发送，用于预览效果，发布上线后才写入智能体。
     * 开放接口与分享链接自行构造请求，不会携带这些字段。
     */
    private List<String> knowledgeBaseIdsDraft;
    private String knowledgeModeDraft;
    private List<String> skillIdsDraft;
    private com.shimeta.rag.deep.VerifiedPolicy verifiedPolicyDraft;
    private List<PromptVariable> promptVariablesDraft;
    private Integer memoryTurnsDraft;
    private Boolean memoryCompressionDraft;
    /** 「有哪些 / 多少家」回答方式草稿（MODEL / AUTO / DIRECT），为空用智能体已发布的 */
    private String entityAnswerModeDraft;

    public String getEntityAnswerModeDraft() {
        return entityAnswerModeDraft;
    }

    public void setEntityAnswerModeDraft(String entityAnswerModeDraft) {
        this.entityAnswerModeDraft = entityAnswerModeDraft;
    }

    /** 按需看图（M3）草稿：开关和每天最多看图次数 */
    private Boolean visionAnswerDraft;
    private Integer visionDailyLimitDraft;

    public Boolean getVisionAnswerDraft() {
        return visionAnswerDraft;
    }

    public void setVisionAnswerDraft(Boolean visionAnswerDraft) {
        this.visionAnswerDraft = visionAnswerDraft;
    }

    public Integer getVisionDailyLimitDraft() {
        return visionDailyLimitDraft;
    }

    public void setVisionDailyLimitDraft(Integer visionDailyLimitDraft) {
        this.visionDailyLimitDraft = visionDailyLimitDraft;
    }

    public List<String> getKnowledgeBaseIdsDraft() {
        return knowledgeBaseIdsDraft;
    }

    public void setKnowledgeBaseIdsDraft(List<String> knowledgeBaseIdsDraft) {
        this.knowledgeBaseIdsDraft = knowledgeBaseIdsDraft;
    }

    public String getKnowledgeModeDraft() {
        return knowledgeModeDraft;
    }

    public void setKnowledgeModeDraft(String knowledgeModeDraft) {
        this.knowledgeModeDraft = knowledgeModeDraft;
    }

    public com.shimeta.rag.deep.VerifiedPolicy getVerifiedPolicyDraft() {
        return verifiedPolicyDraft;
    }

    public void setVerifiedPolicyDraft(com.shimeta.rag.deep.VerifiedPolicy verifiedPolicyDraft) {
        this.verifiedPolicyDraft = verifiedPolicyDraft;
    }

    public List<String> getSkillIdsDraft() {
        return skillIdsDraft;
    }

    public void setSkillIdsDraft(List<String> skillIdsDraft) {
        this.skillIdsDraft = skillIdsDraft;
    }

    /** 调试页工具草稿里的参数绑定：函数名 → (参数 → 变量名)；为空时用已发布的 tools_config */
    private java.util.Map<String, java.util.Map<String, String>> toolParamBindingsDraft;

    public java.util.Map<String, java.util.Map<String, String>> getToolParamBindingsDraft() {
        return toolParamBindingsDraft;
    }

    public void setToolParamBindingsDraft(java.util.Map<String, java.util.Map<String, String>> toolParamBindingsDraft) {
        this.toolParamBindingsDraft = toolParamBindingsDraft;
    }

    public List<PromptVariable> getPromptVariablesDraft() {
        return promptVariablesDraft;
    }

    public void setPromptVariablesDraft(List<PromptVariable> promptVariablesDraft) {
        this.promptVariablesDraft = promptVariablesDraft;
    }

    public Integer getMemoryTurnsDraft() {
        return memoryTurnsDraft;
    }

    public void setMemoryTurnsDraft(Integer memoryTurnsDraft) {
        this.memoryTurnsDraft = memoryTurnsDraft;
    }

    public Boolean getMemoryCompressionDraft() {
        return memoryCompressionDraft;
    }

    public void setMemoryCompressionDraft(Boolean memoryCompressionDraft) {
        this.memoryCompressionDraft = memoryCompressionDraft;
    }

    public java.util.Map<String, Object> getToolConfigs() {
        return toolConfigs;
    }

    public void setToolConfigs(java.util.Map<String, Object> toolConfigs) {
        this.toolConfigs = toolConfigs;
    }

    public java.util.Map<String, Object> getInputs() {
        return inputs;
    }

    public void setInputs(java.util.Map<String, Object> inputs) {
        this.inputs = inputs;
    }

    public Boolean getTraceEnabled() {
        return traceEnabled;
    }

    public void setTraceEnabled(Boolean traceEnabled) {
        this.traceEnabled = traceEnabled;
    }
    /** 开放接口本轮的 message_id，写进工作流运行记录 */
    private String messageId;

    public String getMessageId() {
        return messageId;
    }

    public void setMessageId(String messageId) {
        this.messageId = messageId;
    }
}
