-- FAQ 直答没命中时的处理：FALLBACK 交给模型（默认）/ FIXED 返回固定回答
ALTER TABLE agents ADD COLUMN IF NOT EXISTS faq_direct_miss_mode VARCHAR(16) NOT NULL DEFAULT 'FALLBACK';
ALTER TABLE agents ADD COLUMN IF NOT EXISTS faq_direct_miss_reply TEXT;
