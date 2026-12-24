-- V66（v2.1.0 A+B）：FAQ 多问一答与问题向量持久化
-- 1. knowledge_faq_aliases：FAQ 的相似问法（别名）。只关联 FAQ，答案、图片、视频永远从 FAQ 读取。
--    strict_key 是严格键（保留小数点、负号、百分号和型号连接符），同一知识库内唯一，防止一个问法指向两条 FAQ。
-- 2. knowledge_faqs.direct_strict：仅按审核问法直答（只有标准问和已生效别名的严格匹配能直答）。
-- 3. faq_question_vectors：FAQ 直答用的问题向量（只嵌入问题文本，不含答案）。
--    id = sha256(知识库 | 模型指纹 | 问题文本)，按内容寻址：改问法只产生新向量，旧任务写回不会覆盖新内容。

CREATE TABLE IF NOT EXISTS knowledge_faq_aliases (
    id VARCHAR(64) PRIMARY KEY,
    faq_id VARCHAR(64) NOT NULL REFERENCES knowledge_faqs (id) ON DELETE CASCADE,
    knowledge_base_id VARCHAR(64) NOT NULL,
    question VARCHAR(200) NOT NULL,
    strict_key VARCHAR(400) NOT NULL,
    source VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_by VARCHAR(64),
    created_at TIMESTAMP,
    updated_at TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_kfaq_alias_faq ON knowledge_faq_aliases (faq_id);
CREATE UNIQUE INDEX IF NOT EXISTS uq_kfaq_alias_kb_key ON knowledge_faq_aliases (knowledge_base_id, strict_key);

ALTER TABLE knowledge_faqs ADD COLUMN IF NOT EXISTS direct_strict BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE IF NOT EXISTS faq_question_vectors (
    id VARCHAR(64) PRIMARY KEY,
    knowledge_base_id VARCHAR(64) NOT NULL,
    model_fp VARCHAR(64) NOT NULL,
    dimension INTEGER NOT NULL,
    vector BYTEA NOT NULL,
    created_at TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_fqv_kb_model ON faq_question_vectors (knowledge_base_id, model_fp);
