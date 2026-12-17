-- V62: 文档自定义分块设置（JSON，为空表示默认），重建索引时沿用
ALTER TABLE knowledge_documents ADD COLUMN IF NOT EXISTS chunk_settings TEXT;
