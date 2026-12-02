-- Execute manually before deploying the application (migration files are not auto-run).
CREATE TABLE IF NOT EXISTS task_groups (
 id BIGSERIAL PRIMARY KEY,
 user_id BIGINT NOT NULL,
 name VARCHAR(100) NOT NULL CHECK (length(trim(name)) > 0),
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
ALTER TABLE tasks ADD COLUMN IF NOT EXISTS group_id BIGINT REFERENCES task_groups(id) ON DELETE SET NULL;
CREATE INDEX IF NOT EXISTS idx_tasks_group_id ON tasks(group_id);
CREATE INDEX IF NOT EXISTS idx_task_groups_user_id ON task_groups(user_id);
