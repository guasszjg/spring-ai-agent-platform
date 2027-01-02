package com.shimeta.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 来源设置：权威等级、有效期、能不能用于深度检索。没有记录按权威 50、长期有效 */
@Entity
@Table(name = "rag_source_policy")
public class RagSourcePolicy {

    public static final String DOCUMENT = "DOCUMENT";
    public static final String FAQ = "FAQ";
    public static final int DEFAULT_AUTHORITY = 50;

    /** 知识库ID:类型:来源ID */
    @Id
    @Column(length = 320)
    private String id;
    @Column(name = "kb_id", nullable = false, length = 128)
    private String kbId;
    @Column(name = "source_kind", nullable = false, length = 24)
    private String sourceKind;
    @Column(name = "source_id", nullable = false, length = 128)
    private String sourceId;
    @Column(nullable = false)
    private int authority = DEFAULT_AUTHORITY;
    @Column(nullable = false)
    private boolean usable = true;
    @Column(name = "valid_from")
    private LocalDateTime validFrom;
    @Column(name = "valid_until")
    private LocalDateTime validUntil;
    @Column(nullable = false)
    private long revision;
    @Column(name = "updated_at")
    private LocalDateTime updatedAt;
    @Column(name = "updated_by", length = 128)
    private String updatedBy;

    public static String key(String kbId, String kind, String sourceId) {
        return kbId + ":" + kind + ":" + sourceId;
    }

    public boolean usableAt(LocalDateTime time) {
        return usable && (validFrom == null || !time.isBefore(validFrom))
                && (validUntil == null || !time.isAfter(validUntil));
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getKbId() { return kbId; }
    public void setKbId(String kbId) { this.kbId = kbId; }
    public String getSourceKind() { return sourceKind; }
    public void setSourceKind(String sourceKind) { this.sourceKind = sourceKind; }
    public String getSourceId() { return sourceId; }
    public void setSourceId(String sourceId) { this.sourceId = sourceId; }
    public int getAuthority() { return authority; }
    public void setAuthority(int authority) { this.authority = authority; }
    public boolean isUsable() { return usable; }
    public void setUsable(boolean usable) { this.usable = usable; }
    public LocalDateTime getValidFrom() { return validFrom; }
    public void setValidFrom(LocalDateTime validFrom) { this.validFrom = validFrom; }
    public LocalDateTime getValidUntil() { return validUntil; }
    public void setValidUntil(LocalDateTime validUntil) { this.validUntil = validUntil; }
    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
}
