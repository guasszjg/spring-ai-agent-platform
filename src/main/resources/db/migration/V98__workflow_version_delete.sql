-- V98：删除工作流版本只做标记，版本号不回收，运行记录和上线记录仍对得上
ALTER TABLE workflow_versions ADD COLUMN IF NOT EXISTS deleted BOOLEAN NOT NULL DEFAULT FALSE;
