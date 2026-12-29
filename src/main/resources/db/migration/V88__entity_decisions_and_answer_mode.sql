-- V88：结构化知识优化
-- 1. knowledge_entity_decisions：人工确认 / 排除的标签，按「知识库 + 名称 + 位置」保存，独立于自动提取结果，
--    重新提取、重建索引后保留；撤销即删除这一行的对应标签。
-- 2. agents.entity_answer_mode：「有哪些 / 多少家」的回答方式：MODEL 模型整理（为空同此，老智能体保持原行为）、
--    AUTO 自动（数量和精确名单平台直接回答，推荐比较交给模型）、DIRECT 平台直接回答。
CREATE TABLE IF NOT EXISTS knowledge_entity_decisions (
    id VARCHAR(64) PRIMARY KEY,
    knowledge_base_id VARCHAR(64) NOT NULL,
    entity_key VARCHAR(300) NOT NULL,
    entity_name VARCHAR(200),
    tags TEXT,
    excluded_tags TEXT,
    note VARCHAR(500),
    decided_by VARCHAR(64),
    decided_at TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_kent_decision ON knowledge_entity_decisions (knowledge_base_id, entity_key);
ALTER TABLE agents ADD COLUMN IF NOT EXISTS entity_answer_mode VARCHAR(16);
