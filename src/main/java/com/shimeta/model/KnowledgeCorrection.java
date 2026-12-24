package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 日志纠错记录（v2.2 D）：对应会话日志里的一轮问答（messageId 是助手消息 ID）。
 * 待审核的修改不影响线上知识；生效时写进 FAQ，beforeJson / afterJson 保存改前改后的内容，撤销时按它恢复。
 */
@Entity
@Table(name = "knowledge_corrections")
public class KnowledgeCorrection {

    /** 关联已有 FAQ：把用户的问法加为这条 FAQ 的相似问法 */
    public static final String KIND_LINK_FAQ = "LINK_FAQ";
    /** 新建 FAQ：问题用用户的问法，答案由运营人员填写 */
    public static final String KIND_NEW_FAQ = "NEW_FAQ";
    /** 修正已有 FAQ 的答案 */
    public static final String KIND_FIX_ANSWER = "FIX_ANSWER";
    /** 无需处理（闲聊、噪声、无关等） */
    public static final String KIND_IGNORE = "IGNORE";

    public static final String PENDING = "PENDING";
    public static final String APPLIED = "APPLIED";
    public static final String REJECTED = "REJECTED";
    public static final String IGNORED = "IGNORED";
    public static final String REVERTED = "REVERTED";
    /** 「无需处理」被重新打开：这轮问答可以重新纠错 */
    public static final String REOPENED = "REOPENED";

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 64)
    private String agentId;

    @Column(nullable = false, length = 64)
    private String conversationId;

    @Column(nullable = false, length = 64)
    private String messageId;

    @Column(length = 64)
    private String userMessageId;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String question;

    @Column(columnDefinition = "TEXT")
    private String reply;

    @Column(nullable = false, length = 16)
    private String kind;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(length = 64)
    private String knowledgeBaseId;

    @Column(length = 64)
    private String faqId;

    @Column(length = 200)
    private String aliasText;

    @Column(columnDefinition = "TEXT")
    private String newQuestion;

    @Column(columnDefinition = "TEXT")
    private String newAnswer;

    @Column(length = 100)
    private String category;

    @Column(length = 32)
    private String reason;

    @Column(length = 500)
    private String note;

    @Column(columnDefinition = "TEXT")
    private String beforeJson;

    @Column(columnDefinition = "TEXT")
    private String afterJson;

    @Column(length = 64)
    private String createdBy;

    private LocalDateTime createdAt;

    @Column(length = 64)
    private String reviewedBy;

    private LocalDateTime reviewedAt;

    @Column(length = 64)
    private String revertedBy;

    private LocalDateTime revertedAt;

    @PrePersist
    void prePersist() {
        if (id == null || id.isBlank()) {
            id = "kc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
    }

    /** 这轮问答是否还占着纠错记录（待审核、已生效、已忽略时不能再建一条） */
    public boolean active() {
        return PENDING.equals(status) || APPLIED.equals(status) || IGNORED.equals(status);
    }
    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getAgentId() {
        return agentId;
    }

    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    public String getConversationId() {
        return conversationId;
    }

    public void setConversationId(String conversationId) {
        this.conversationId = conversationId;
    }

    public String getMessageId() {
        return messageId;
    }

    public void setMessageId(String messageId) {
        this.messageId = messageId;
    }

    public String getUserMessageId() {
        return userMessageId;
    }

    public void setUserMessageId(String userMessageId) {
        this.userMessageId = userMessageId;
    }

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question;
    }

    public String getReply() {
        return reply;
    }

    public void setReply(String reply) {
        this.reply = reply;
    }

    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getKnowledgeBaseId() {
        return knowledgeBaseId;
    }

    public void setKnowledgeBaseId(String knowledgeBaseId) {
        this.knowledgeBaseId = knowledgeBaseId;
    }

    public String getFaqId() {
        return faqId;
    }

    public void setFaqId(String faqId) {
        this.faqId = faqId;
    }

    public String getAliasText() {
        return aliasText;
    }

    public void setAliasText(String aliasText) {
        this.aliasText = aliasText;
    }

    public String getNewQuestion() {
        return newQuestion;
    }

    public void setNewQuestion(String newQuestion) {
        this.newQuestion = newQuestion;
    }

    public String getNewAnswer() {
        return newAnswer;
    }

    public void setNewAnswer(String newAnswer) {
        this.newAnswer = newAnswer;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public String getBeforeJson() {
        return beforeJson;
    }

    public void setBeforeJson(String beforeJson) {
        this.beforeJson = beforeJson;
    }

    public String getAfterJson() {
        return afterJson;
    }

    public void setAfterJson(String afterJson) {
        this.afterJson = afterJson;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public String getReviewedBy() {
        return reviewedBy;
    }

    public void setReviewedBy(String reviewedBy) {
        this.reviewedBy = reviewedBy;
    }

    public LocalDateTime getReviewedAt() {
        return reviewedAt;
    }

    public void setReviewedAt(LocalDateTime reviewedAt) {
        this.reviewedAt = reviewedAt;
    }

    public String getRevertedBy() {
        return revertedBy;
    }

    public void setRevertedBy(String revertedBy) {
        this.revertedBy = revertedBy;
    }

    public LocalDateTime getRevertedAt() {
        return revertedAt;
    }

    public void setRevertedAt(LocalDateTime revertedAt) {
        this.revertedAt = revertedAt;
    }
}
