-- V77：图文关联第二批：每张图记下关联依据（候选分块、各自来源和分数、没采用的原因，JSON），
-- 以及要不要人看一眼（link_review：NO_BEFORE 找不到紧前正文 / SPLIT 紧前紧后落在不同分块且图里文字分不出来；空为不用）
ALTER TABLE knowledge_figures ADD COLUMN IF NOT EXISTS link_review VARCHAR(16);
ALTER TABLE knowledge_figures ADD COLUMN IF NOT EXISTS link_evidence TEXT;
