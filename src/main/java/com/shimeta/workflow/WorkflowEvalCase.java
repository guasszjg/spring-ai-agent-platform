package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 一道评测题 */
@Entity
@Table(name = "workflow_eval_cases")
public class WorkflowEvalCase {
    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "workflow_id", nullable = false, length = 64)
    private String workflowId;
    @Column(nullable = false, length = 1000)
    private String question;
    @Column(name = "must_contain", length = 1000)
    private String mustContain;
    @Column(name = "must_exclude", length = 1000)
    private String mustExclude;
    @Column(name = "expected_node", length = 64)
    private String expectedNode;
    @Column(name = "reference_answer", length = 2000)
    private String referenceAnswer;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    public WorkflowEvalCase() {
    }

    public WorkflowEvalCase(String id, String workflowId) {
        this.id = id;
        this.workflowId = workflowId;
        this.createdAt = LocalDateTime.now();
    }

    public void set(String question, String mustContain, String mustExclude, String expectedNode, String referenceAnswer) {
        this.question = question;
        this.mustContain = mustContain;
        this.mustExclude = mustExclude;
        this.expectedNode = expectedNode;
        this.referenceAnswer = referenceAnswer;
    }

    public String getId() { return id; }
    public String getWorkflowId() { return workflowId; }
    public String getQuestion() { return question; }
    public String getMustContain() { return mustContain; }
    public String getMustExclude() { return mustExclude; }
    public String getExpectedNode() { return expectedNode; }
    public String getReferenceAnswer() { return referenceAnswer; }
}
