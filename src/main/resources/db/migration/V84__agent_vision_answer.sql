-- V84：按需看图（M3）：智能体开关（默认关）和每天最多看图次数
ALTER TABLE agents ADD COLUMN IF NOT EXISTS vision_answer BOOLEAN DEFAULT FALSE;
ALTER TABLE agents ADD COLUMN IF NOT EXISTS vision_daily_limit INTEGER;
