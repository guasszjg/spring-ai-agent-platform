-- V93：用户自己存的工作流模板（只新增一张表）。模板里不存知识库、工具和模型通道。
CREATE TABLE IF NOT EXISTS workflow_templates (
    id VARCHAR(64) PRIMARY KEY,
    owner_id VARCHAR(64) NOT NULL,
    name VARCHAR(100) NOT NULL,
    description VARCHAR(500),
    category VARCHAR(20) NOT NULL,
    icon VARCHAR(20),
    definition TEXT NOT NULL,
    created_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_workflow_templates_owner ON workflow_templates (owner_id, created_at);
