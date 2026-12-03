-- 接入终端「设备管控」增加每日对话次数上限，和 V53 的总次数上限同时生效，哪个先用完就按哪个拦截
-- chat_daily_limit：每日对话次数上限（为空不限）
-- chat_daily_used / chat_daily_date：chat_daily_date 当天的已用次数；日期不是今天时视为 0，下一次计数时自动从 1 开始
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS chat_daily_limit BIGINT;
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS chat_daily_used BIGINT NOT NULL DEFAULT 0;
ALTER TABLE client_credentials ADD COLUMN IF NOT EXISTS chat_daily_date DATE;
