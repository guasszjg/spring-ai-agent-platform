-- V76：图文关联第一批（按位置关联）。记下每次图片出现在页面上的上下边（从页顶算起，0～1）
-- 和图片紧前、紧后的正文（各最多 80 字），用来判断图片属于哪一步。同一张图在文档里出现几次就存几条。
ALTER TABLE knowledge_figures ADD COLUMN IF NOT EXISTS pos_top DOUBLE PRECISION;
ALTER TABLE knowledge_figures ADD COLUMN IF NOT EXISTS pos_bottom DOUBLE PRECISION;
ALTER TABLE knowledge_figures ADD COLUMN IF NOT EXISTS anchor_before VARCHAR(200);
ALTER TABLE knowledge_figures ADD COLUMN IF NOT EXISTS anchor_after VARCHAR(200);
