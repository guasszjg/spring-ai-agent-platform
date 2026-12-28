-- V79：分块开头、结尾在 PDF 的第几页（0 起），图文关联时算出并保存，不再每次读 PDF；-1 为找过没找到，空为还没算
ALTER TABLE knowledge_document_chunks ADD COLUMN IF NOT EXISTS page_start INTEGER;
ALTER TABLE knowledge_document_chunks ADD COLUMN IF NOT EXISTS page_end INTEGER;
-- 取图时没收录的图各有多少张（装饰 / 太小 / 读不出 / 超上限），文档图片页显示
ALTER TABLE knowledge_documents ADD COLUMN IF NOT EXISTS figure_skip_stats VARCHAR(200);
