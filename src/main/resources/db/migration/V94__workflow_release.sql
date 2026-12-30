-- V94：版本和上线放到工作流自己身上；删掉「工作流智能体」绑定（3.0.0 未发布过，仅测试库有数据）。
ALTER TABLE workflows ADD COLUMN IF NOT EXISTS online_version_id VARCHAR(64);
ALTER TABLE workflows ADD COLUMN IF NOT EXISTS release_state VARCHAR(16) NOT NULL DEFAULT 'DRAFT';
ALTER TABLE workflows ADD COLUMN IF NOT EXISTS release_revision BIGINT NOT NULL DEFAULT 1;

CREATE TABLE IF NOT EXISTS workflow_release_logs (
    id VARCHAR(64) PRIMARY KEY,
    workflow_id VARCHAR(64) NOT NULL,
    action VARCHAR(16) NOT NULL,
    from_version_no INTEGER,
    to_version_no INTEGER,
    reason VARCHAR(200),
    actor_id VARCHAR(64),
    actor_name VARCHAR(100),
    created_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_wrl_workflow ON workflow_release_logs (workflow_id, created_at);

DROP TABLE IF EXISTS agent_workflow_binding_logs;
DROP TABLE IF EXISTS agent_workflow_bindings;
