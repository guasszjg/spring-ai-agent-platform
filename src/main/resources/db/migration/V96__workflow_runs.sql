-- V96：工作流运行记录（日志页和统计用），只新增一张表；删工作流时一起删
CREATE TABLE IF NOT EXISTS workflow_runs (
    id VARCHAR(64) PRIMARY KEY,
    workflow_id VARCHAR(64) NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    version_no INTEGER,
    channel VARCHAR(16) NOT NULL,
    conversation_id VARCHAR(100),
    account VARCHAR(100),
    status VARCHAR(12) NOT NULL,
    error VARCHAR(500),
    message VARCHAR(600),
    reply VARCHAR(600),
    path TEXT,
    steps TEXT,
    duration_ms BIGINT NOT NULL,
    prompt_tokens INTEGER NOT NULL DEFAULT 0,
    completion_tokens INTEGER NOT NULL DEFAULT 0,
    started_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_workflow_runs_time ON workflow_runs (workflow_id, started_at DESC);
CREATE INDEX IF NOT EXISTS idx_workflow_runs_started ON workflow_runs (started_at);
