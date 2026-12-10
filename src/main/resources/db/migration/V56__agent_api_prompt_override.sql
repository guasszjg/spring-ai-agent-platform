-- 允许开放接口在对话请求里用 system_prompt 覆盖智能体提示词，默认关闭
ALTER TABLE agents ADD COLUMN IF NOT EXISTS api_prompt_override BOOLEAN NOT NULL DEFAULT FALSE;
