-- V61: 分享链接固定变量值（JSON 对象，如 {"nav_device":"D01"}）。访客看不到也改不了这些变量
ALTER TABLE agent_share_links ADD COLUMN IF NOT EXISTS fixed_inputs TEXT;
