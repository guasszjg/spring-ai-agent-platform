-- 接入终端「设备管控」：联网搜索次数（博查 / DeepSeek 联网搜索工具每次真实调用计一次）
-- web_search_limit / web_search_used / web_search_reset_at：总次数上限、累计已用、上次清零时间
-- web_search_daily_limit / web_search_daily_used / web_search_daily_date：每日上限、该日已用、计数日期（不是今天时视为 0）
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS web_search_limit BIGINT;
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS web_search_used BIGINT NOT NULL DEFAULT 0;
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS web_search_reset_at TIMESTAMP;
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS web_search_daily_limit BIGINT;
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS web_search_daily_used BIGINT NOT NULL DEFAULT 0;
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS web_search_daily_date DATE;
