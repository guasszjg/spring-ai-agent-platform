-- V74（v2.2 E）：知识运营看板的决策事件。每轮对话只写一条（id 即本轮请求 ID），
-- 记下 FAQ 直答是否尝试、结果、候选分数和实际回复途径。不保存问题原文，看问题时按 user_message_id 回查会话消息。
-- 明细默认保留 30 天（app.ops.event-retention-days）。

CREATE TABLE IF NOT EXISTS knowledge_ops_events (
    id VARCHAR(64) PRIMARY KEY,
    agent_id VARCHAR(64) NOT NULL,
    channel VARCHAR(16) NOT NULL,
    conversation_id VARCHAR(64),
    message_id VARCHAR(64),
    user_message_id VARCHAR(64),
    kb_ids VARCHAR(1000),
    faq_outcome VARCHAR(16) NOT NULL,
    faq_id VARCHAR(64),
    hit_kb_id VARCHAR(64),
    method VARCHAR(16),
    reason VARCHAR(300),
    top_score DOUBLE PRECISION,
    top_question VARCHAR(500),
    threshold DOUBLE PRECISION,
    reply_path VARCHAR(16) NOT NULL,
    success BOOLEAN NOT NULL DEFAULT TRUE,
    first_token_ms BIGINT,
    elapsed_ms BIGINT,
    prompt_tokens INTEGER NOT NULL DEFAULT 0,
    completion_tokens INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_ops_events_agent_time ON knowledge_ops_events (agent_id, created_at);
CREATE INDEX IF NOT EXISTS idx_ops_events_hit_kb_time ON knowledge_ops_events (hit_kb_id, created_at);
CREATE INDEX IF NOT EXISTS idx_ops_events_time ON knowledge_ops_events (created_at);
