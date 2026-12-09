-- V23__ai_chat_message_metadata.sql
-- 为 AI 聊天消息表补充运行耗时与用户反馈字段

ALTER TABLE ai_chat_messages
    ADD COLUMN IF NOT EXISTS duration_ms INTEGER,
    ADD COLUMN IF NOT EXISTS feedback VARCHAR(16);
