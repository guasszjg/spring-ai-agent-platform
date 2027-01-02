-- v4.0 步骤 10：评测结果记深度检索的停止原因
ALTER TABLE agent_qa_results ADD COLUMN IF NOT EXISTS stop_reason VARCHAR(32);
