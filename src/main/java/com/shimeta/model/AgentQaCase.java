package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/** 智能体问答评测题目（v2.2 F）。列表字段存 JSON 数组；knowledgeBaseIds 为空表示用智能体绑定的知识库 */
@Entity
@Table(name = "agent_qa_cases")
public class AgentQaCase {

    public static final String PATH_ANY = "ANY";
    /** 应该 FAQ 直答（可指定 FAQ） */
    public static final String PATH_FAQ = "FAQ";
    /** 不应该 FAQ 直答（反例，如金额不同的问法） */
    public static final String PATH_NOT_FAQ = "NOT_FAQ";
    /** 应该拒答：固定回答，或回答里说明无法确认 */
    public static final String PATH_REFUSE = "REFUSE";

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 64)
    private String agentId;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String question;

    @Column(length = 200)
    private String groupName;

    @Column(nullable = false)
    private Boolean holdout = false;

    @Column(columnDefinition = "TEXT")
    private String knowledgeBaseIds;

    @Column(nullable = false, length = 16)
    private String expectPath = PATH_ANY;

    @Column(length = 64)
    private String expectFaqId;

    @Column(columnDefinition = "TEXT")
    private String forbidFaqIds;

    @Column(columnDefinition = "TEXT")
    private String mustContain;

    @Column(columnDefinition = "TEXT")
    private String mustNotContain;

    @Column(nullable = false, length = 8)
    private String expectMedia = "ANY";

    @Column(length = 500)
    private String note;

    @Column(nullable = false, length = 16)
    private String source = "MANUAL";

    @Column(length = 64)
    private String sourceRef;

    /** v4.0：SIMPLE / COMPOUND / ENUM / MISSING / CONFLICT / ACCESS */
    @Column(length = 16)
    private String category;

    /** 枚举题：回答里必须出现的条目名称（JSON 数组） */
    @Column(columnDefinition = "TEXT")
    private String expectedIds;

    @Column(nullable = false)
    private Boolean allowRefusal = false;

    @Column(nullable = false)
    private Boolean enabled = true;

    @Column(length = 64)
    private String createdBy;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    @PrePersist
    void prePersist() {
        if (id == null || id.isBlank()) {
            id = "qc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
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

    public String getAgentId() {
        return agentId;
    }

    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    public String getQuestion() {
        return question;
    }

    public void setQuestion(String question) {
        this.question = question;
    }

    public String getGroupName() {
        return groupName;
    }

    public void setGroupName(String groupName) {
        this.groupName = groupName;
    }

    public Boolean getHoldout() {
        return holdout;
    }

    public void setHoldout(Boolean holdout) {
        this.holdout = holdout;
    }

    public String getKnowledgeBaseIds() {
        return knowledgeBaseIds;
    }

    public void setKnowledgeBaseIds(String knowledgeBaseIds) {
        this.knowledgeBaseIds = knowledgeBaseIds;
    }

    public String getExpectPath() {
        return expectPath;
    }

    public void setExpectPath(String expectPath) {
        this.expectPath = expectPath;
    }

    public String getExpectFaqId() {
        return expectFaqId;
    }

    public void setExpectFaqId(String expectFaqId) {
        this.expectFaqId = expectFaqId;
    }

    public String getForbidFaqIds() {
        return forbidFaqIds;
    }

    public void setForbidFaqIds(String forbidFaqIds) {
        this.forbidFaqIds = forbidFaqIds;
    }

    public String getMustContain() {
        return mustContain;
    }

    public void setMustContain(String mustContain) {
        this.mustContain = mustContain;
    }

    public String getMustNotContain() {
        return mustNotContain;
    }

    public void setMustNotContain(String mustNotContain) {
        this.mustNotContain = mustNotContain;
    }

    public String getExpectMedia() {
        return expectMedia;
    }

    public void setExpectMedia(String expectMedia) {
        this.expectMedia = expectMedia;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public String getSourceRef() {
        return sourceRef;
    }

    public void setSourceRef(String sourceRef) {
        this.sourceRef = sourceRef;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getExpectedIds() {
        return expectedIds;
    }

    public void setExpectedIds(String expectedIds) {
        this.expectedIds = expectedIds;
    }

    public Boolean getAllowRefusal() {
        return allowRefusal;
    }

    public void setAllowRefusal(Boolean allowRefusal) {
        this.allowRefusal = allowRefusal;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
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

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
