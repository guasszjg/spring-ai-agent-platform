-- V76：图文知识库 M2b 图片数据集。
-- 在知识库里直接上传的图片也存在 knowledge_figures，source = UPLOAD；文档内嵌图片 source = DOCUMENT。
-- 每张上传的图片对应一条只有一张图的文档记录（document_id），删除文档时图片一起删。
ALTER TABLE knowledge_figures ADD COLUMN IF NOT EXISTS source VARCHAR(16) NOT NULL DEFAULT 'DOCUMENT';
-- 人工改过描述后，重新识别不再覆盖
ALTER TABLE knowledge_figures ADD COLUMN IF NOT EXISTS description_edited BOOLEAN NOT NULL DEFAULT FALSE;
CREATE INDEX IF NOT EXISTS idx_kf_kb_source ON knowledge_figures (knowledge_base_id, source);