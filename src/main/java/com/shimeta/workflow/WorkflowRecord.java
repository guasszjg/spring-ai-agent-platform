package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 工作流资源：草稿和修订号。发布出的版本见 {@link WorkflowVersion}。 */
@Entity
@Table(name = "workflows")
public class WorkflowRecord {
    public static final String ACTIVE = "ACTIVE";
    public static final String ARCHIVED = "ARCHIVED";
    /** 上线状态 */
    public static final String DRAFT = "DRAFT";
    public static final String ONLINE = "ONLINE";
    public static final String OFFLINE = "OFFLINE";

    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "owner_id", nullable = false, length = 64)
    private String ownerId;
    @Column(nullable = false, length = 100)
    private String name;
    @Column(length = 500)
    private String description;
    @Column(length = 20)
    private String icon;
    @Column(nullable = false, columnDefinition = "TEXT")
    private String draft;
    @Column(nullable = false)
    private long revision = 1;
    @Column(nullable = false, length = 16)
    private String status = ACTIVE;
    @Column(name = "online_version_id", length = 64)
    private String onlineVersionId;
    @Column(name = "release_state", nullable = false, length = 16)
    private String releaseState = DRAFT;
    /** 上线操作的修订号，防止两个人同时切版本 */
    @Column(name = "release_revision", nullable = false)
    private long releaseRevision = 1;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getOwnerId() { return ownerId; }
    public void setOwnerId(String ownerId) { this.ownerId = ownerId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getIcon() { return icon; }
    public void setIcon(String icon) { this.icon = icon; }
    public String getOnlineVersionId() { return onlineVersionId; }
    public String getReleaseState() { return releaseState; }
    public long getReleaseRevision() { return releaseRevision; }

    public void release(String versionId, String state) {
        this.onlineVersionId = versionId;
        this.releaseState = state;
        this.releaseRevision++;
    }

    public String getDraft() { return draft; }
    public void setDraft(String draft) { this.draft = draft; }
    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}