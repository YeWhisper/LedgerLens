-- 旧账号允许大小写混排。新申请按小写工号检查占用，不改动存量身份。
CREATE INDEX workbench_account_normalized ON workbench_account (lower(username));

-- 待审申请与可登录身份分表。处理结束后只保留审计记录，不保留申请中的口令摘要。
CREATE TABLE workbench_application (
    application_id uuid PRIMARY KEY,
    username varchar(120) NOT NULL UNIQUE,
    tenant_id varchar(120) NOT NULL,
    full_name varchar(80) NOT NULL,
    password_hash varchar(100) NOT NULL,
    submitted_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX workbench_application_queue ON workbench_application (tenant_id, submitted_at, application_id);
CREATE INDEX workbench_application_age ON workbench_application (submitted_at);

CREATE TABLE workbench_session (
    session_id varchar(36) PRIMARY KEY,
    username varchar(120) NOT NULL REFERENCES workbench_account(username) ON DELETE CASCADE,
    role_name varchar(16) NOT NULL,
    expires_at timestamptz NOT NULL
);
CREATE INDEX workbench_session_user ON workbench_session (username);
CREATE INDEX workbench_session_expiry ON workbench_session (expires_at);

CREATE TABLE workbench_request_limit (
    source_key varchar(64) PRIMARY KEY,
    started_at timestamptz NOT NULL DEFAULT now(),
    attempts integer NOT NULL DEFAULT 1
);
CREATE INDEX workbench_request_age ON workbench_request_limit (started_at);

-- 运行角色仅能追加审计。不记录密码、令牌、姓名或原始 IP。
CREATE TABLE workbench_account_event (
    event_id uuid PRIMARY KEY,
    occurred_at timestamptz NOT NULL DEFAULT now(),
    trace_id text NOT NULL,
    tenant_id varchar(120) NOT NULL,
    actor varchar(120) NOT NULL,
    action varchar(32) NOT NULL,
    username varchar(120) NOT NULL,
    application_id uuid,
    role_name varchar(16)
);
CREATE INDEX workbench_account_event_history ON workbench_account_event (tenant_id, username, occurred_at DESC);
