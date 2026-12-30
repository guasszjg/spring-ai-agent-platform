-- V99：工作流运营：点赞点踩、告警
ALTER TABLE workflow_runs ADD COLUMN IF NOT EXISTS message_id VARCHAR(40);
ALTER TABLE workflow_runs ADD COLUMN IF NOT EXISTS feedback VARCHAR(4);
ALTER TABLE workflow_runs ADD COLUMN IF NOT EXISTS feedback_note VARCHAR(500);
ALTER TABLE workflow_runs ADD COLUMN IF NOT EXISTS feedback_at TIMESTAMP;
CREATE INDEX IF NOT EXISTS idx_workflow_runs_message ON workflow_runs (workflow_id, message_id);

CREATE TABLE IF NOT EXISTS workflow_alerts (
    workflow_id VARCHAR(64) PRIMARY KEY REFERENCES workflows (id) ON DELETE CASCADE,
    config_cipher TEXT NOT NULL,
    updated_at TIMESTAMP NOT NULL
);

CREATE TABLE IF NOT EXISTS workflow_alert_events (
    id VARCHAR(64) PRIMARY KEY,
    workflow_id VARCHAR(64) NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    kind VARCHAR(20) NOT NULL,
    message VARCHAR(500) NOT NULL,
    created_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_workflow_alert_events ON workflow_alert_events (workflow_id, created_at DESC);
