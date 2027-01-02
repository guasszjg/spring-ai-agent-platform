-- v4.0 步骤 04：智能体的深度检索策略
ALTER TABLE agents ADD COLUMN IF NOT EXISTS verified_policy TEXT;
ALTER TABLE agents ADD COLUMN IF NOT EXISTS verified_policy_revision BIGINT DEFAULT 0;