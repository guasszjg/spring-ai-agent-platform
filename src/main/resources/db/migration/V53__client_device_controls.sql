-- 接入终端「设备管控」：在全局护栏策略之外，对单台终端再收紧（两者同时生效）
-- max_input_chars：单次输入最大字符数；allowed_hours：允许调用时段 HH:mm-HH:mm
-- chat_call_limit：累计对话次数上限（为空不限）；chat_calls_used：已用次数，只由计数语句原子增减；chat_calls_reset_at：上次清零时间
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS max_input_chars INT;
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS allowed_hours VARCHAR(32);
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS chat_call_limit BIGINT;
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS chat_calls_used BIGINT NOT NULL DEFAULT 0;
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS chat_calls_reset_at TIMESTAMP;
