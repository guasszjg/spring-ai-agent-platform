-- V72（v2.2 D）：从对话日志纠错。每条记录对应日志里的一轮问答（按助手消息 ID 定位），
-- 操作分为关联已有 FAQ（加相似问法）、新建 FAQ、修正已有答案、标记无需处理。
-- 待审核的修改不影响线上知识；生效时写进 FAQ，并保存改前改后的内容，撤销时按它恢复。

CREATE TABLE IF NOT EXISTS knowledge_corrections (
    id VARCHAR(64) PRIMARY KEY,
    agent_id VARCHAR(64) NOT NULL,
    conversation_id VARCHAR(64) NOT NULL,
    message_id VARCHAR(64) NOT NULL,
    user_message_id VARCHAR(64),
    question TEXT NOT NULL,
    reply TEXT,
    kind VARCHAR(16) NOT NULL,
    status VARCHAR(16) NOT NULL,
    knowledge_base_id VARCHAR(64),
    faq_id VARCHAR(64),
    alias_text VARCHAR(200),
    new_question TEXT,
    new_answer TEXT,
    category VARCHAR(100),
    reason VARCHAR(32),
    note VARCHAR(500),
    before_json TEXT,
    after_json TEXT,
    created_by VARCHAR(64),
    created_at TIMESTAMP,
    reviewed_by VARCHAR(64),
    reviewed_at TIMESTAMP,
    reverted_by VARCHAR(64),
    reverted_at TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_corrections_message ON knowledge_corrections (message_id);
CREATE INDEX IF NOT EXISTS idx_corrections_kb_status ON knowledge_corrections (knowledge_base_id, status, created_at);
CREATE INDEX IF NOT EXISTS idx_corrections_conversation ON knowledge_corrections (conversation_id);
