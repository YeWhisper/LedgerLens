-- 固定本次运行可挂载的工作流版本，恢复后仍然使用同一份配置。
ALTER TABLE gw_run
    ADD COLUMN mounted_plan jsonb;
CREATE TABLE gw_mount
(
    child_id uuid PRIMARY KEY,
    run_id   uuid NOT NULL REFERENCES gw_run (id)
);
CREATE INDEX gw_mount_parent ON gw_mount (run_id);
