-- V97：工作流环境变量（整份加密存一行），删工作流时一起删
CREATE TABLE IF NOT EXISTS workflow_env (
    workflow_id VARCHAR(64) PRIMARY KEY REFERENCES workflows (id) ON DELETE CASCADE,
    data_cipher TEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
