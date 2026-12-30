package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 一个工作流的告警设置，整份加密（里面有机器人地址） */
@Entity
@Table(name = "workflow_alerts")
public class WorkflowAlert {
    @Id
    @Column(name = "workflow_id", length = 64)
    private String workflowId;
    @Column(name = "config_cipher", nullable = false, columnDefinition = "TEXT")
    private String configCipher;
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public WorkflowAlert() {
    }

    public WorkflowAlert(String workflowId, String configCipher) {
        this.workflowId = workflowId;
        this.configCipher = configCipher;
        this.updatedAt = LocalDateTime.now();
    }

    public String getWorkflowId() { return workflowId; }
    public String getConfigCipher() { return configCipher; }
}
