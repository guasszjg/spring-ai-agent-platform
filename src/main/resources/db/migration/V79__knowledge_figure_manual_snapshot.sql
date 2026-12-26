-- V79：人工关联在分块重建后不丢。人工关联记下分块正文的开头、结尾（去空白各 60 字），重建后按它找回新分块；
-- 找不到或有多段一样时不自动改挂，列入待确认。同时记下人工决定的操作人和时间。
ALTER TABLE knowledge_chunk_figures ADD COLUMN IF NOT EXISTS chunk_head VARCHAR(80);
ALTER TABLE knowledge_chunk_figures ADD COLUMN IF NOT EXISTS chunk_tail VARCHAR(80);
ALTER TABLE knowledge_chunk_figures ADD COLUMN IF NOT EXISTS decided_by VARCHAR(64);
ALTER TABLE knowledge_chunk_figures ADD COLUMN IF NOT EXISTS decided_at TIMESTAMP;
ALTER TABLE knowledge_figures ADD COLUMN IF NOT EXISTS decided_by VARCHAR(64);
ALTER TABLE knowledge_figures ADD COLUMN IF NOT EXISTS decided_at TIMESTAMP;
-- 已有的人工关联补上分块快照
UPDATE knowledge_chunk_figures l
   SET chunk_head = LEFT(regexp_replace(c.content, '\s', '', 'g'), 60),
       chunk_tail = RIGHT(regexp_replace(c.content, '\s', '', 'g'), 60)
  FROM knowledge_document_chunks c
 WHERE c.id = l.chunk_id AND l.relation_type = 'MANUAL' AND l.chunk_head IS NULL;
