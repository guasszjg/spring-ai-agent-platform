-- V67（v2.1.0 U）：模型网关「按用途设置默认模型」
-- 用途：CHAT 对话（沿用 gateway_policies 的默认 / 降级通道，这里不存）、ASSISTANT 平台 AI 助手、
--       BACKGROUND 后台生成（问答对提取、相似问法、补充索引）、VISION 图片识别。
-- 旧的 gateway_policies.assistant_provider_id / assistant_model 迁成 ASSISTANT 一行；旧字段保留一个版本，写入时同步。

CREATE TABLE IF NOT EXISTS model_usage_defaults (
    usage_key VARCHAR(32) PRIMARY KEY,
    provider_id VARCHAR(64),
    model VARCHAR(128),
    fallback_provider_id VARCHAR(64),
    fallback_model VARCHAR(128),
    updated_by VARCHAR(64),
    updated_at TIMESTAMP
);

INSERT INTO model_usage_defaults (usage_key, provider_id, model, updated_at)
SELECT 'ASSISTANT', assistant_provider_id, assistant_model, NOW()
FROM gateway_policies
WHERE id = 'default' AND assistant_provider_id IS NOT NULL AND assistant_provider_id <> ''
ON CONFLICT (usage_key) DO NOTHING;

-- 通道里哪些模型支持图片输入（逗号分隔），图片识别用途只能选这些模型
ALTER TABLE llm_providers ADD COLUMN IF NOT EXISTS vision_models TEXT;
