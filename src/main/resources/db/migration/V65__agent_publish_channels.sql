-- V65: 智能体第三方发布渠道（飞书 / 钉钉 / 企业微信 / 微信个人号桥接 / 微信公众号）
CREATE TABLE IF NOT EXISTS agent_publish_channels (
    id VARCHAR(64) PRIMARY KEY,
    agent_id VARCHAR(64) NOT NULL,
    channel_type VARCHAR(32) NOT NULL,
    code VARCHAR(64) NOT NULL UNIQUE,
    name VARCHAR(100) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    rpm_limit INTEGER,
    max_tokens BIGINT,
    daily_token_quota BIGINT,
    expires_at TIMESTAMP,
    trigger_mode VARCHAR(16) NOT NULL DEFAULT 'AT_ONLY',
    trigger_keywords TEXT,
    welcome_message TEXT,
    fallback_message TEXT,
    fixed_inputs TEXT,
    config_json TEXT,
    secrets_cipher TEXT,
    api_key_id VARCHAR(64),
    message_count BIGINT NOT NULL DEFAULT 0,
    token_count BIGINT NOT NULL DEFAULT 0,
    daily_token_used BIGINT NOT NULL DEFAULT 0,
    daily_token_date DATE,
    last_used_at TIMESTAMP,
    last_error VARCHAR(500),
    last_error_at TIMESTAMP,
    created_by VARCHAR(64),
    created_at TIMESTAMP,
    updated_at TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_publish_channels_agent_type
    ON agent_publish_channels (agent_id, channel_type);
