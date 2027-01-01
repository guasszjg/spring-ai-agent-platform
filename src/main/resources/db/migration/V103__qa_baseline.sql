-- v4.0 步骤 01：评测题目类别和期望、基线批次、模型能力检测
ALTER TABLE agent_qa_cases ADD COLUMN IF NOT EXISTS category VARCHAR(16);
ALTER TABLE agent_qa_cases ADD COLUMN IF NOT EXISTS expected_ids TEXT;
ALTER TABLE agent_qa_cases ADD COLUMN IF NOT EXISTS allow_refusal BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE agent_qa_runs ADD COLUMN IF NOT EXISTS batch_id VARCHAR(64);
ALTER TABLE agent_qa_runs ADD COLUMN IF NOT EXISTS knowledge_mode VARCHAR(16);
ALTER TABLE agent_qa_results ADD COLUMN IF NOT EXISTS in_context BOOLEAN;
ALTER TABLE agent_qa_results ADD COLUMN IF NOT EXISTS model_calls INTEGER;
ALTER TABLE llm_providers ADD COLUMN IF NOT EXISTS capability_probe TEXT;