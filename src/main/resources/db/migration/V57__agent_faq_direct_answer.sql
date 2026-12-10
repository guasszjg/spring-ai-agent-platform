-- FAQ 优先直答：问题与 FAQ 匹配得足够准时直接返回标准答案，不调用模型；默认关闭
ALTER TABLE agents ADD COLUMN IF NOT EXISTS faq_direct_answer BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE agents ADD COLUMN IF NOT EXISTS faq_direct_threshold DOUBLE PRECISION;
ALTER TABLE agents ADD COLUMN IF NOT EXISTS faq_direct_skip_on_prompt BOOLEAN NOT NULL DEFAULT FALSE;
