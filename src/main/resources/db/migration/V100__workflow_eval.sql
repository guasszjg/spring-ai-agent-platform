-- V100：工作流评测、上线门禁、灰度
CREATE TABLE IF NOT EXISTS workflow_eval_cases (
    id VARCHAR(64) PRIMARY KEY,
    workflow_id VARCHAR(64) NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    question VARCHAR(1000) NOT NULL,
    must_contain VARCHAR(1000),
    must_exclude VARCHAR(1000),
    expected_node VARCHAR(64),
    reference_answer VARCHAR(2000),
    created_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_workflow_eval_cases ON workflow_eval_cases (workflow_id, created_at);

CREATE TABLE IF NOT EXISTS workflow_eval_runs (
    id VARCHAR(64) PRIMARY KEY,
    workflow_id VARCHAR(64) NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    version_no INTEGER,
    status VARCHAR(12) NOT NULL,
    total INTEGER NOT NULL,
    passed INTEGER NOT NULL,
    results TEXT,
    error VARCHAR(500),
    created_by VARCHAR(100),
    created_at TIMESTAMP NOT NULL,
    finished_at TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_workflow_eval_runs ON workflow_eval_runs (workflow_id, created_at DESC);

CREATE TABLE IF NOT EXISTS workflow_release_rules (
    workflow_id VARCHAR(64) PRIMARY KEY REFERENCES workflows (id) ON DELETE CASCADE,
    gate_enabled BOOLEAN NOT NULL,
    min_pass_rate INTEGER NOT NULL,
    canary_version_id VARCHAR(64),
    canary_percent INTEGER NOT NULL,
    canary_channels VARCHAR(100)
);
