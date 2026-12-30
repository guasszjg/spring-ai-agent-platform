package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

@Entity
@Table(name = "workflow_env")
public class WorkflowEnvRecord {

    @Id
    @Column(name = "workflow_id", length = 64)
    private String workflowId;
    @Column(name = "data_cipher", nullable = false, columnDefinition = "TEXT")
    private String dataCipher;
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public WorkflowEnvRecord() {
    }

    public WorkflowEnvRecord(String workflowId, String dataCipher) {
        this.workflowId = workflowId;
        this.dataCipher = dataCipher;
        this.updatedAt = LocalDateTime.now();
    }

    public String getDataCipher() { return dataCipher; }
}
