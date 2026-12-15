package com.shimeta.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

public class OpenApiChatRequest {

    @JsonProperty("message")
    @JsonAlias({"query", "prompt", "input", "content", "question"})
    private String message;

    @JsonProperty("response_mode")
    @JsonAlias({"responseMode", "mode"})
    private String responseMode = "streaming";

    @JsonProperty("conversation_id")
    @JsonAlias({"conversationId"})
    private String conversationId;

    @JsonProperty("agent_id")
    @JsonAlias({"agentId"})
    private String agentId;

    @JsonProperty("end_user")
    @JsonAlias({"endUser"})
    private String endUser;

    private String user;

    @JsonProperty("device_id")
    @JsonAlias("deviceId")
    private String deviceId;

    public String getDeviceId() { return deviceId; }
    public void setDeviceId(String value) { deviceId = value; }

    @JsonProperty("inputs")
    @JsonAlias({"variables"})
    private java.util.Map<String, Object> inputs;

    @JsonProperty("knowledge_base_ids")
    @JsonAlias({"knowledgeBaseIds"})
    private List<String> knowledgeBaseIds;
    /** 本轮使用的提示词；需要智能体打开「允许接口覆盖提示词」 */
    @JsonProperty("system_prompt")
    @JsonAlias({"systemPrompt"})
    private String systemPrompt;
    /** replace（默认）替换智能体提示词；append 追加在智能体提示词之后 */
    @JsonProperty("prompt_mode")
    @JsonAlias({"promptMode"})
    private String promptMode;
    public String getSystemPrompt() {
        return systemPrompt;
    }
    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }
    public String getPromptMode() {
        return promptMode;
    }
    public void setPromptMode(String promptMode) {
        this.promptMode = promptMode;
    }

    public List<String> getKnowledgeBaseIds() {
        return knowledgeBaseIds;
    }

    public void setKnowledgeBaseIds(List<String> knowledgeBaseIds) {
        this.knowledgeBaseIds = knowledgeBaseIds;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public String getResponseMode() {
        return responseMode != null && !responseMode.isBlank() ? responseMode : "streaming";
    }

    public void setResponseMode(String responseMode) {
        this.responseMode = responseMode;
    }

    @JsonProperty("stream")
    public void setStream(Boolean stream) {
        if (Boolean.TRUE.equals(stream)) {
            this.responseMode = "streaming";
        } else if (Boolean.FALSE.equals(stream)) {
            this.responseMode = "blocking";
        }
    }

    public String getConversationId() {
        return conversationId;
    }

    public void setConversationId(String conversationId) {
        this.conversationId = conversationId;
    }

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public String getAgentId() {
        return agentId;
    }

    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    public String getEndUser() {
        return endUser;
    }

    public void setEndUser(String endUser) {
        this.endUser = endUser;
    }

    public java.util.Map<String, Object> getInputs() {
        return inputs;
    }

    public void setInputs(java.util.Map<String, Object> inputs) {
        this.inputs = inputs;
    }
}
