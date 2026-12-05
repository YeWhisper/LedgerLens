-- 工作区按已鉴权的会话保存。容器到期后，可以从这些文件恢复隔离计算所需的输入。
CREATE TABLE sandbox_session
(
    thread_id  uuid PRIMARY KEY REFERENCES gw_thread (id),
    tenant     text        NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX sandbox_session_expiry ON sandbox_session (updated_at);
CREATE TABLE sandbox_file
(
    thread_id uuid  NOT NULL REFERENCES sandbox_session (thread_id) ON DELETE CASCADE,
    name      text  NOT NULL,
    content   bytea NOT NULL CHECK (octet_length(content) <= 24576),
    PRIMARY KEY (thread_id, name)
);
