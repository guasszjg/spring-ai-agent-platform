-- V83：视觉模型复核待确认的图（默认关）：用图片识别模型看图，从候选段落里选一段
ALTER TABLE knowledge_bases ADD COLUMN IF NOT EXISTS figure_vlm_review BOOLEAN NOT NULL DEFAULT FALSE;
