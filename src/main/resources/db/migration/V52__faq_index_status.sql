-- FAQ 批量导入（3.10）：FAQ 的向量索引状态。批量导入先写库、后台分批建索引；单条新增失败也记录原因。
-- INDEXED：已建索引（已有数据默认值）；PENDING：等待后台建索引；FAILED：建索引失败，index_error 为原因
ALTER TABLE knowledge_faqs ADD COLUMN IF NOT EXISTS index_status VARCHAR(16) NOT NULL DEFAULT 'INDEXED';
ALTER TABLE knowledge_faqs ADD COLUMN IF NOT EXISTS index_error VARCHAR(300);
CREATE INDEX IF NOT EXISTS idx_kfaq_index_status ON knowledge_faqs (knowledge_base_id, index_status);
