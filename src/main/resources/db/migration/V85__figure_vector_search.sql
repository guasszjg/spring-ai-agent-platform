-- V85：M4 跨模态检索
-- 1. embedding_configs：标记模型能不能处理图片（image_input）、多模态请求格式（request_format）、
--    哪一个用作「图片向量」（image_active，最多一个，和文字生效的 is_active 分开）
-- 2. knowledge_bases：以图检索开关（默认关）和相似度门槛（为空用默认值）
-- 3. knowledge_figure_vectors：每张图的图片向量（float32 小端序，已归一化），按模型指纹区分，换模型不会混用
ALTER TABLE embedding_configs ADD COLUMN IF NOT EXISTS image_input BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE embedding_configs ADD COLUMN IF NOT EXISTS request_format VARCHAR(32);
ALTER TABLE embedding_configs ADD COLUMN IF NOT EXISTS image_active BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS figure_vector_search BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS figure_vector_threshold DOUBLE PRECISION;
CREATE TABLE IF NOT EXISTS knowledge_figure_vectors (
    figure_id VARCHAR(64) PRIMARY KEY,
    knowledge_base_id VARCHAR(64) NOT NULL,
    model_fp VARCHAR(64) NOT NULL,
    figure_sha VARCHAR(64),
    dimension INTEGER NOT NULL,
    vector BYTEA NOT NULL,
    created_at TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_kfv_kb_model ON knowledge_figure_vectors (knowledge_base_id, model_fp);
