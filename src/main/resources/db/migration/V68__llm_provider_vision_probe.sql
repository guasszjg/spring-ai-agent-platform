-- V68：模型网关「图片理解」页，记录每个图片理解模型最近一次看图测试的结果（JSON：模型名小写 → 状态、说明、耗时、时间）
ALTER TABLE llm_providers ADD COLUMN IF NOT EXISTS vision_probe TEXT;
