-- V80：每份文档的图片处理统计（JSON）：取图耗时、取出张数、识别模型调用次数、缓存命中、token、识别耗时、失败张数
ALTER TABLE knowledge_documents ADD COLUMN IF NOT EXISTS figure_stats TEXT;
