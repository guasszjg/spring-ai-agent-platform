package com.shimeta.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/** 工作流开放接口的对话请求。字段和智能体对话接口同名 */
public record OpenWorkflowRequest(
        @JsonAlias({"query", "content", "question"}) String message,
        Map<String, Object> inputs,
        @JsonProperty("conversation_id") @JsonAlias("conversationId") String conversationId,
        String user,
        @JsonProperty("response_mode") @JsonAlias({"responseMode", "mode"}) String responseMode) {
}
