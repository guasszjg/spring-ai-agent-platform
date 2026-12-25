-- V75：图文知识库 M1 + M2。文档里的内嵌图片单独存一张表，按图注或图片识别出的文字关联到同一文档的切片；
-- 识别结果按 图片 sha256 + 识别方式 + 模型 + 提示词版本 缓存，同一张图只识别一次。
-- 知识库默认仍是纯文字模式（content_mode 为空或 TEXT），已有知识库的行为不变。

CREATE TABLE IF NOT EXISTS knowledge_figures (
    id VARCHAR(64) PRIMARY KEY,
    knowledge_base_id VARCHAR(64) NOT NULL,
    document_id VARCHAR(64) NOT NULL,
    chunk_document_id VARCHAR(64),
    figure_no INTEGER NOT NULL DEFAULT 0,
    object_key VARCHAR(500) NOT NULL,
    thumbnail_key VARCHAR(500),
    sha256 VARCHAR(64) NOT NULL,
    mime_type VARCHAR(64),
    width INTEGER,
    height INTEGER,
    size_bytes BIGINT,
    page_index INTEGER,
    section_title VARCHAR(300),
    caption VARCHAR(500),
    caption_edited BOOLEAN NOT NULL DEFAULT FALSE,
    recognized_text TEXT,
    description TEXT,
    recognizer VARCHAR(16),
    recognizer_model VARCHAR(200),
    prompt_version VARCHAR(16),
    recognition_status VARCHAR(16) NOT NULL DEFAULT 'NONE',
    link_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    error_message VARCHAR(500),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP,
    updated_at TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_kf_doc ON knowledge_figures (document_id, figure_no);
CREATE INDEX IF NOT EXISTS idx_kf_kb_status ON knowledge_figures (knowledge_base_id, recognition_status);

CREATE TABLE IF NOT EXISTS knowledge_chunk_figures (
    id VARCHAR(64) PRIMARY KEY,
    chunk_id VARCHAR(64) NOT NULL,
    figure_id VARCHAR(64) NOT NULL,
    relation_type VARCHAR(16) NOT NULL,
    match_score DOUBLE PRECISION,
    created_at TIMESTAMP,
    CONSTRAINT uk_chunk_figure UNIQUE (chunk_id, figure_id)
);
CREATE INDEX IF NOT EXISTS idx_kcf_figure ON knowledge_chunk_figures (figure_id);

CREATE TABLE IF NOT EXISTS knowledge_figure_recognitions (
    id VARCHAR(64) PRIMARY KEY,
    sha256 VARCHAR(64) NOT NULL,
    recognizer VARCHAR(16) NOT NULL,
    recognizer_model VARCHAR(200) NOT NULL,
    prompt_version VARCHAR(16) NOT NULL,
    recognized_text TEXT,
    description TEXT,
    tokens INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMP,
    CONSTRAINT uk_figure_recognition UNIQUE (sha256, recognizer, recognizer_model, prompt_version)
);

ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS content_mode VARCHAR(16);
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS image_recognition VARCHAR(16);
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS image_recognition_provider_id VARCHAR(64);
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS image_recognition_model VARCHAR(200);
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS image_limit INTEGER;
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS cloud_image_recognition_allowed BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS image_text_retrieval_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS image_description_retrieval_enabled BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS image_recognition_calls BIGINT NOT NULL DEFAULT 0;
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS image_recognition_tokens BIGINT NOT NULL DEFAULT 0;

-- M2 图片派生切片（chunk_type = FIGURE）和图片描述索引项（chunk_type = INDEX）指向哪张图
ALTER TABLE knowledge_document_chunks ADD COLUMN IF NOT EXISTS figure_id VARCHAR(64);
CREATE INDEX IF NOT EXISTS idx_kdc_figure ON knowledge_document_chunks (figure_id);
CREATE INDEX IF NOT EXISTS idx_kdc_parent ON knowledge_document_chunks (parent_chunk_id);
