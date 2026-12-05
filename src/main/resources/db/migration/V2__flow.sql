CREATE TABLE flow_instance
(
    id          uuid PRIMARY KEY,
    tenant      varchar(120) NOT NULL,
    owner_id    varchar(120) NOT NULL,
    question    text         NOT NULL,
    plan        jsonb        NOT NULL,
    status      varchar(16)  NOT NULL CHECK (status IN ('READY', 'RUNNING', 'RETRYABLE', 'PAUSED', 'SUCCEEDED')),
    token       uuid,
    lease_until timestamptz,
    result      jsonb,
    created_at  timestamptz  NOT NULL DEFAULT clock_timestamp()
);
CREATE TABLE flow_step
(
    run_id  uuid         NOT NULL REFERENCES flow_instance (id),
    name    varchar(120) NOT NULL,
    ordinal integer      NOT NULL,
    status  varchar(16)  NOT NULL CHECK (status IN ('TODO', 'IN_PROGRESS', 'DONE', 'SKIPPED', 'FAILED')),
    PRIMARY KEY (run_id, name)
);
CREATE UNIQUE INDEX flow_single_active ON flow_step (run_id) WHERE status='IN_PROGRESS';
CREATE TABLE flow_checkpoint
(
    run_id   uuid         NOT NULL,
    step     varchar(120) NOT NULL,
    node     varchar(64)  NOT NULL,
    agent    varchar(64)  NOT NULL,
    status   varchar(16)  NOT NULL,
    attempts integer      NOT NULL DEFAULT 0,
    reply    jsonb,
    PRIMARY KEY (run_id, step, node),
    FOREIGN KEY (run_id, step) REFERENCES flow_step (run_id, name)
);
CREATE TABLE flow_event
(
    seq    bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id uuid         NOT NULL REFERENCES flow_instance (id),
    kind   varchar(40)  NOT NULL,
    node   varchar(120) NOT NULL,
    detail varchar(256) NOT NULL,
    at     timestamptz  NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX flow_event_stream ON flow_event (run_id, seq);
CREATE TABLE flow_todo
(
    run_id  uuid         NOT NULL REFERENCES flow_instance (id),
    ordinal integer      NOT NULL CHECK (ordinal BETWEEN 1 AND 48),
    title   varchar(300) NOT NULL,
    status  varchar(16)  NOT NULL CHECK (status IN ('TODO', 'IN_PROGRESS', 'DONE', 'SKIPPED', 'FAILED')),
    PRIMARY KEY (run_id, ordinal)
);
CREATE UNIQUE INDEX flow_todo_one_active ON flow_todo (run_id) WHERE status='IN_PROGRESS';
ALTER TABLE flow_checkpoint
    ADD COLUMN todo_ordinal integer;
ALTER TABLE flow_checkpoint
    ADD FOREIGN KEY (run_id, todo_ordinal) REFERENCES flow_todo (run_id, ordinal);
