package com.shimeta.workflow;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.LocalDateTime;

/** 用户存的模板。定义里已经去掉知识库、工具和模型通道 */
@Entity
@Table(name = "workflow_templates")
public class WorkflowTemplate {

    @Id
    @Column(length = 64)
    private String id;
    @Column(name = "owner_id", nullable = false, length = 64)
    private String ownerId;
    @Column(nullable = false, length = 100)
    private String name;
    @Column(length = 500)
    private String description;
    @Column(nullable = false, length = 20)
    private String category;
    @Column(length = 20)
    private String icon;
    @Column(nullable = false, columnDefinition = "TEXT")
    private String definition;
    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    protected WorkflowTemplate() {
    }

    public WorkflowTemplate(String id, String ownerId, String name, String description, String category, String icon,
                            String definition) {
        this.id = id;
        this.ownerId = ownerId;
        this.name = name;
        this.description = description;
        this.category = category;
        this.icon = icon;
        this.definition = definition;
        this.createdAt = LocalDateTime.now();
    }

    public String getId() { return id; }
    public String getOwnerId() { return ownerId; }
    public String getName() { return name; }
    public String getDescription() { return description; }
    public String getCategory() { return category; }
    public String getIcon() { return icon; }
    public String getDefinition() { return definition; }
    public LocalDateTime getCreatedAt() { return createdAt; }
}
