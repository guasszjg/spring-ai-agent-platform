-- V91：工作流图标（只新增一列，旧记录为空时页面用默认图标）。
ALTER TABLE workflows ADD COLUMN IF NOT EXISTS icon VARCHAR(20);
