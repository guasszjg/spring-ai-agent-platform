package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 一轮运行记录。输入输出只存脱敏后的摘要。 */
@Entity
@Table(name = "workflow_runs")
public class WorkflowRun {

    public static final String SUCCESS = "SUCCESS";
    /** 走了某个节点的「出错」出口，但仍回了话 */
    public static final String ERROR = "ERROR";
    /** 整轮没跑完 */
    public static final String FAILED = "FAILED";
    public static final String STOPPED = "STOPPED";

    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "workflow_id", nullable = false, length = 64)
    private String workflowId;
    @Column(name = "version_no")
    private Integer versionNo;
    @Column(nullable = false, length = 16)
    private String channel;
    @Column(name = "conversation_id", length = 100)
    private String conversationId;
    @Column(length = 100)
    private String account;
    @Column(nullable = false, length = 12)
    private String status;
    @Column(length = 500)
    private String error;
    @Column(length = 600)
    private String message;
    @Column(length = 600)
    private String reply;
    /** 走过的节点，形如 ,start,faq,end,，按节点筛选用 */
    @Column(columnDefinition = "TEXT")
    private String path;
    @Column(columnDefinition = "TEXT")
    private String steps;
    @Column(name = "duration_ms", nullable = false)
    private long durationMs;
    @Column(name = "prompt_tokens", nullable = false)
    private int promptTokens;
    @Column(name = "completion_tokens", nullable = false)
    private int completionTokens;
    @Column(name = "started_at", nullable = false)
    private LocalDateTime startedAt;
    /** 开放接口返回的 message_id，点赞点踩靠它找到这一轮 */
    @Column(name = "message_id", length = 40)
    private String messageId;
    @Column(length = 4)
    private String feedback;
    @Column(name = "feedback_note", length = 500)
    private String feedbackNote;
    @Column(name = "feedback_at")
    private LocalDateTime feedbackAt;

    public WorkflowRun() {
    }

    public WorkflowRun(String id, String workflowId, Integer versionNo, String channel, String conversationId,
                       String account, String status, String error, String message, String reply, String path,
                       String steps, long durationMs, int promptTokens, int completionTokens, LocalDateTime startedAt) {
        this.id = id;
        this.workflowId = workflowId;
        this.versionNo = versionNo;
        this.channel = channel;
        this.conversationId = conversationId;
        this.account = account;
        this.status = status;
        this.error = error;
        this.message = message;
        this.reply = reply;
        this.path = path;
        this.steps = steps;
        this.durationMs = durationMs;
        this.promptTokens = promptTokens;
        this.completionTokens = completionTokens;
        this.startedAt = startedAt;
    }

    public String getMessageId() { return messageId; }
    public void setMessageId(String messageId) { this.messageId = messageId; }
    public String getFeedback() { return feedback; }
    public String getFeedbackNote() { return feedbackNote; }

    /** rating 为空表示撤销 */
    public void rate(String rating, String note) {
        this.feedback = rating;
        this.feedbackNote = rating == null ? null : note;
        this.feedbackAt = rating == null ? null : LocalDateTime.now();
    }

    public String getId() { return id; }
    public String getWorkflowId() { return workflowId; }
    public Integer getVersionNo() { return versionNo; }
    public String getChannel() { return channel; }
    public String getConversationId() { return conversationId; }
    public String getAccount() { return account; }
    public String getStatus() { return status; }
    public String getError() { return error; }
    public String getMessage() { return message; }
    public String getReply() { return reply; }
    public String getPath() { return path; }
    public String getSteps() { return steps; }
    public long getDurationMs() { return durationMs; }
    public int getPromptTokens() { return promptTokens; }
    public int getCompletionTokens() { return completionTokens; }
    public LocalDateTime getStartedAt() { return startedAt; }
}
