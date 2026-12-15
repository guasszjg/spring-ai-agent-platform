-- 回答附带的图片、视频和导航地图，用于分享页等重新打开会话时还原
ALTER TABLE agent_conversation_messages ADD COLUMN IF NOT EXISTS attachments_json TEXT;
