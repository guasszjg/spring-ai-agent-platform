-- V71（v2.1.0 C 第二步）：文档分块的补充索引项。审核通过的「顾客可能怎么问」存成 chunk_type = 'INDEX' 的切片：
-- 只用于召回（向量和 BM25），命中后交给模型的是原分块内容；document_id 为空，不出现在文档详情和问答对提取里。
-- index_document_id / index_source_id 记录它属于哪个文档、哪个分块，文档删除或重建时一并处理。
ALTER TABLE knowledge_document_chunks ADD COLUMN IF NOT EXISTS index_source_id VARCHAR(64);
ALTER TABLE knowledge_document_chunks ADD COLUMN IF NOT EXISTS index_document_id VARCHAR(64);
CREATE INDEX IF NOT EXISTS idx_kdc_index_doc ON knowledge_document_chunks (index_document_id);

ALTER TABLE knowledge_gen_candidates ADD COLUMN IF NOT EXISTS document_id VARCHAR(64);
ALTER TABLE knowledge_gen_candidates ADD COLUMN IF NOT EXISTS index_chunk_id VARCHAR(64);
CREATE INDEX IF NOT EXISTS idx_gen_cand_doc ON knowledge_gen_candidates (document_id);
