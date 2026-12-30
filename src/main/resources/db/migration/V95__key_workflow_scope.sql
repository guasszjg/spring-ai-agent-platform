-- V95：开放凭证可限定能调用哪些工作流（只新增一列，空表示账号下全部）。
ALTER TABLE open_api_keys ADD COLUMN IF NOT EXISTS workflow_scope TEXT;
