CREATE TABLE gw_thread
(
    id         uuid PRIMARY KEY,
    tenant     varchar(120) NOT NULL,
    owner_id   varchar(120) NOT NULL,
    title      varchar(128) NOT NULL,
    created_at timestamptz  NOT NULL DEFAULT now()
);
CREATE TABLE gw_document
(
    id         uuid PRIMARY KEY,
    tenant     varchar(120) NOT NULL,
    owner_id   varchar(120) NOT NULL,
    label      varchar(200) NOT NULL,
    mime       varchar(128) NOT NULL,
    digest     char(64)     NOT NULL,
    chunks     jsonb        NOT NULL,
    metadata   jsonb        NOT NULL,
    created_at timestamptz  NOT NULL DEFAULT now()
);
CREATE TABLE gw_run
(
    id           uuid PRIMARY KEY,
    thread_id    uuid         NOT NULL REFERENCES gw_thread (id),
    tenant       varchar(120) NOT NULL,
    owner_id     varchar(120) NOT NULL,
    fingerprint  char(64)     NOT NULL,
    payload      jsonb        NOT NULL,
    scopes       jsonb        NOT NULL,
    plan         jsonb        NOT NULL,
    state        text         NOT NULL CHECK (state IN ('QUEUED', 'RUNNING', 'PAUSED', 'DONE', 'FAILED')),
    result       text,
    attempt      int          NOT NULL DEFAULT 0,
    lease_until  timestamptz,
    available_at timestamptz  NOT NULL DEFAULT now(),
    created_at   timestamptz  NOT NULL DEFAULT now()
);
CREATE INDEX gw_work ON gw_run (state, available_at, lease_until) WHERE state IN ('QUEUED','RUNNING');
CREATE INDEX gw_history ON gw_run (thread_id, created_at);
CREATE TABLE gw_event
(
    seq        bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id     uuid        NOT NULL REFERENCES gw_run (id),
    event      jsonb       NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX gw_stream ON gw_event (run_id, seq);
