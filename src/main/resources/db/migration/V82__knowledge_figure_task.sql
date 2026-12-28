-- V82：取图任务状态（QUEUED / RUNNING），进程重启后把没做完的文档重新排队取图
ALTER TABLE knowledge_documents ADD COLUMN IF NOT EXISTS figure_task VARCHAR(16);
