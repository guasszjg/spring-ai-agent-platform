-- V69：Rerank 模型和 OCR 引擎可以设一个备用（默认调用失败时改用它）。向量模型不设备用：换模型后已入库的向量不通用。
ALTER TABLE rerank_configs ADD COLUMN IF NOT EXISTS is_fallback BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE ocr_configs ADD COLUMN IF NOT EXISTS is_fallback BOOLEAN NOT NULL DEFAULT FALSE;
