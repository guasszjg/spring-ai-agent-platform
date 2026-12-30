-- V92：工作流会话变量（只新增一张表）。id 是会话键的哈希。
CREATE TABLE IF NOT EXISTS workflow_sessions (
    id VARCHAR(64) PRIMARY KEY,
    data TEXT NOT NULL,
    expires_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_workflow_sessions_expires ON workflow_sessions (expires_at);
