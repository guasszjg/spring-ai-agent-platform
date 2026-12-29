package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 发布出的版本，写入后不再修改。 */
@Entity
@Table(name = "workflow_versions")
public class WorkflowVersion {
    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "workflow_id", nullable = false, length = 64)
    private String workflowId;
    @Column(name = "version_no", nullable = false)
    private int versionNo;
    @Column(nullable = false, columnDefinition = "TEXT")
    private String definition;
    @Column(name = "source_revision", nullable = false)
    private long sourceRevision;
    @Column(length = 200)
    private String note;
    @Column(name = "published_by", length = 64)
    private String publishedBy;
    @Column(name = "published_at", nullable = false)
    private LocalDateTime publishedAt;

    public WorkflowVersion() {
    }

    public WorkflowVersion(String id, String workflowId, int versionNo, String definition, long sourceRevision,
                           String note, String publishedBy) {
        this.id = id;
        this.workflowId = workflowId;
        this.versionNo = versionNo;
        this.definition = definition;
        this.sourceRevision = sourceRevision;
        this.note = note;
        this.publishedBy = publishedBy;
        this.publishedAt = LocalDateTime.now();
    }

    public String getId() { return id; }
    public String getWorkflowId() { return workflowId; }
    public int getVersionNo() { return versionNo; }
    public String getDefinition() { return definition; }
    public long getSourceRevision() { return sourceRevision; }
    public String getNote() { return note; }
    public String getPublishedBy() { return publishedBy; }
    public LocalDateTime getPublishedAt() { return publishedAt; }
}