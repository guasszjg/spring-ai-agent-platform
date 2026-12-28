-- V87：v2.3.0 结构化条目（分类枚举、数量统计、答案核对用）
-- 文档里「【名称】分类：…；位置：…；…」这种固定格式的记录，入库后解析成一条条结构化条目。
-- status：ACTIVE 参与回答；DISABLED 人工停用（重新提取时保留停用状态）。
CREATE TABLE IF NOT EXISTS knowledge_entities (
    id VARCHAR(64) PRIMARY KEY,
    knowledge_base_id VARCHAR(64) NOT NULL,
    document_id VARCHAR(64),
    name VARCHAR(200) NOT NULL,
    name_key VARCHAR(200) NOT NULL,
    category VARCHAR(200),
    attributes TEXT,
    source VARCHAR(16) NOT NULL DEFAULT 'PARSE',
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMP,
    updated_at TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_kent_kb ON knowledge_entities (knowledge_base_id);
CREATE INDEX IF NOT EXISTS idx_kent_doc ON knowledge_entities (document_id);
-- 回答「有哪些」「多少家」时用结构化条目（默认开，有条目才起作用）
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS entity_answer BOOLEAN NOT NULL DEFAULT TRUE;
-- 文档上次提取结构化条目的时间：为空表示还没提取（后台会补）
ALTER TABLE knowledge_documents ADD COLUMN IF NOT EXISTS entity_scanned_at TIMESTAMP;
