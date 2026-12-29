-- V90：可视化工作流（3.0.0 B 批）。只新增表，不改现有智能体。
CREATE TABLE IF NOT EXISTS workflows (
    id VARCHAR(64) PRIMARY KEY,
    owner_id VARCHAR(64) NOT NULL,
    name VARCHAR(100) NOT NULL,
    description VARCHAR(500),
    draft TEXT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_workflows_owner ON workflows (owner_id, updated_at);

CREATE TABLE IF NOT EXISTS workflow_versions (
    id VARCHAR(64) PRIMARY KEY,
    workflow_id VARCHAR(64) NOT NULL,
    version_no INTEGER NOT NULL,
    definition TEXT NOT NULL,
    source_revision BIGINT NOT NULL,
    note VARCHAR(200),
    published_by VARCHAR(64),
    published_at TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_workflow_version ON workflow_versions (workflow_id, version_no);

-- 工作流智能体线上绑定的版本；没有记录的智能体就是普通智能体
CREATE TABLE IF NOT EXISTS agent_workflow_bindings (
    agent_id VARCHAR(64) PRIMARY KEY,
    workflow_id VARCHAR(64) NOT NULL,
    online_version_id VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    updated_by VARCHAR(64),
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_awb_workflow ON agent_workflow_bindings (workflow_id);

CREATE TABLE IF NOT EXISTS agent_workflow_binding_logs (
    id VARCHAR(64) PRIMARY KEY,
    agent_id VARCHAR(64) NOT NULL,
    workflow_id VARCHAR(64) NOT NULL,
    from_version_no INTEGER,
    to_version_no INTEGER NOT NULL,
    reason VARCHAR(200),
    actor_id VARCHAR(64),
    actor_name VARCHAR(100),
    created_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_awbl_agent ON agent_workflow_binding_logs (agent_id, created_at);