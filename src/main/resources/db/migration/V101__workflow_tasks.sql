-- V101：工作流触发器和单次任务
CREATE TABLE IF NOT EXISTS workflow_triggers (
    id VARCHAR(64) PRIMARY KEY,
    workflow_id VARCHAR(64) NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    type VARCHAR(12) NOT NULL,
    name VARCHAR(60) NOT NULL,
    enabled BOOLEAN NOT NULL,
    cron VARCHAR(100),
    message VARCHAR(2000),
    inputs TEXT,
    token_hash VARCHAR(64) UNIQUE,
    notify_cipher TEXT,
    next_at TIMESTAMP,
    last_at TIMESTAMP,
    last_status VARCHAR(12),
    created_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_workflow_triggers ON workflow_triggers (workflow_id);

CREATE TABLE IF NOT EXISTS workflow_tasks (
    id VARCHAR(64) PRIMARY KEY,
    workflow_id VARCHAR(64) NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    source VARCHAR(12) NOT NULL,
    batch_id VARCHAR(64),
    trigger_id VARCHAR(64),
    key_id VARCHAR(64),
    status VARCHAR(12) NOT NULL,
    message VARCHAR(2000),
    inputs TEXT,
    reply TEXT,
    error VARCHAR(500),
    tokens BIGINT NOT NULL DEFAULT 0,
    duration_ms BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL,
    finished_at TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_workflow_tasks ON workflow_tasks (workflow_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_workflow_tasks_batch ON workflow_tasks (batch_id);
