-- 工具调用的身份、参数和配置指纹均在服务端生成。相同调用重试只产生一条审批记录。
CREATE TABLE hitl_request
(
    id         uuid PRIMARY KEY,
    run_id     uuid         NOT NULL REFERENCES gw_run (id),
    tenant     varchar(120) NOT NULL,
    subject    varchar(120) NOT NULL,
    thread_id  uuid         NOT NULL REFERENCES gw_thread (id),
    tool_name  varchar(128) NOT NULL,
    args_hash  char(64)     NOT NULL,
    arguments  jsonb        NOT NULL,
    status     varchar(12)  NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXECUTING', 'CONSUMED', 'EXPIRED')),
    reason     varchar(300),
    decided_by varchar(120),
    receipt    jsonb,
    expires_at timestamptz  NOT NULL DEFAULT now() + interval '15 minutes',
    created_at timestamptz  NOT NULL DEFAULT now(),
    decided_at timestamptz,
    UNIQUE (run_id, tool_name, args_hash)
);
CREATE INDEX hitl_pending ON hitl_request (expires_at) WHERE status='PENDING';
ALTER TABLE gw_run
    ADD COLUMN resume_epoch integer NOT NULL DEFAULT 0;
