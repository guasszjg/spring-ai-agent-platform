package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** 智能体问答评测的逐题结果（v2.2 F）：caseJson 是运行时的题目快照，checksJson 是逐项判定 */
@Entity
@Table(name = "agent_qa_results")
public class AgentQaResult {

    public static final String PASS = "PASS";
    public static final String FAIL = "FAIL";
    /** 超时、模型或网络异常：不算通过也不算答错 */
    public static final String ERROR = "ERROR";
    /** 没有可自动判定的期望，需要人工看 */
    public static final String REVIEW = "REVIEW";

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 64)
    private String runId;

    @Column(nullable = false, length = 64)
    private String caseId;

    @Column(nullable = false)
    private Integer seq;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String caseJson;

    /** v4.0：必含事实在检索出的资料里是否都有；没有必含事实时为空 */
    private Boolean inContext;

    private Integer modelCalls;
    /** 深度检索为什么停下；其他方式为 null */
    @jakarta.persistence.Column(name = "stop_reason", length = 32)
    private String stopReason;

    public String getStopReason() {
        return stopReason;
    }

    public void setStopReason(String stopReason) {
        this.stopReason = stopReason;
    }

    @Column(length = 16)
    private String path;

    @Column(length = 64)
    private String faqId;

    @Column(columnDefinition = "TEXT")
    private String faqQuestion;

    @Column(length = 16)
    private String faqMethod;

    private Double similarity;

    @Column(columnDefinition = "TEXT")
    private String reply;

    @Column(nullable = false)
    private Integer imageCount = 0;

    @Column(nullable = false)
    private Integer videoCount = 0;

    private Long latencyMs;

    @Column(nullable = false)
    private Integer promptTokens = 0;

    @Column(nullable = false)
    private Integer completionTokens = 0;

    @Column(columnDefinition = "TEXT")
    private String checksJson;

    @Column(length = 500)
    private String error;

    @Column(columnDefinition = "TEXT")
    private String traceJson;

    private LocalDateTime createdAt;

    @PrePersist
    void prePersist() {
        if (id == null || id.isBlank()) {
            id = "qs-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getCaseId() {
        return caseId;
    }

    public void setCaseId(String caseId) {
        this.caseId = caseId;
    }

    public Integer getSeq() {
        return seq;
    }

    public void setSeq(Integer seq) {
        this.seq = seq;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Boolean getInContext() {
        return inContext;
    }

    public void setInContext(Boolean inContext) {
        this.inContext = inContext;
    }

    public Integer getModelCalls() {
        return modelCalls;
    }

    public void setModelCalls(Integer modelCalls) {
        this.modelCalls = modelCalls;
    }

    public String getCaseJson() {
        return caseJson;
    }

    public void setCaseJson(String caseJson) {
        this.caseJson = caseJson;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getFaqId() {
        return faqId;
    }

    public void setFaqId(String faqId) {
        this.faqId = faqId;
    }

    public String getFaqQuestion() {
        return faqQuestion;
    }

    public void setFaqQuestion(String faqQuestion) {
        this.faqQuestion = faqQuestion;
    }

    public String getFaqMethod() {
        return faqMethod;
    }

    public void setFaqMethod(String faqMethod) {
        this.faqMethod = faqMethod;
    }

    public Double getSimilarity() {
        return similarity;
    }

    public void setSimilarity(Double similarity) {
        this.similarity = similarity;
    }

    public String getReply() {
        return reply;
    }

    public void setReply(String reply) {
        this.reply = reply;
    }

    public Integer getImageCount() {
        return imageCount;
    }

    public void setImageCount(Integer imageCount) {
        this.imageCount = imageCount;
    }

    public Integer getVideoCount() {
        return videoCount;
    }

    public void setVideoCount(Integer videoCount) {
        this.videoCount = videoCount;
    }

    public Long getLatencyMs() {
        return latencyMs;
    }

    public void setLatencyMs(Long latencyMs) {
        this.latencyMs = latencyMs;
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

    public String getChecksJson() {
        return checksJson;
    }

    public void setChecksJson(String checksJson) {
        this.checksJson = checksJson;
    }

    public String getError() {
        return error;
    }

    public void setError(String error) {
        this.error = error;
    }

    public String getTraceJson() {
        return traceJson;
    }

    public void setTraceJson(String traceJson) {
        this.traceJson = traceJson;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
