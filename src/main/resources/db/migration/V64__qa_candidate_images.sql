-- V64: 待审核问答可配图（JSON 数组，最多 9 张），审核通过时一起写入 FAQ
ALTER TABLE knowledge_qa_candidates ADD COLUMN IF NOT EXISTS image_urls TEXT;
