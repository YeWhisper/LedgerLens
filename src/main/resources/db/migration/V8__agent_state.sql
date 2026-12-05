CREATE TABLE agent_state
(
    tenant     varchar(120) NOT NULL,
    user_id    varchar(160) NOT NULL,
    session_id varchar(512) NOT NULL,
    state_key  varchar(160) NOT NULL,
    body       jsonb        NOT NULL,
    version    bigint       NOT NULL,
    updated_at timestamptz  NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant, user_id, session_id, state_key)
);
CREATE INDEX agent_state_session ON agent_state (tenant, user_id, session_id);
