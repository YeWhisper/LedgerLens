CREATE TABLE intel_turn
(
    seq           bigint GENERATED ALWAYS AS IDENTITY,
    tenant        varchar(120) NOT NULL,
    subject       varchar(120) NOT NULL,
    session_id    uuid         NOT NULL,
    turn_id       uuid         NOT NULL,
    agent         varchar(128) NOT NULL,
    question      text         NOT NULL,
    request_hash  char(64)     NOT NULL,
    result        jsonb        NOT NULL,
    created_at    timestamptz  NOT NULL DEFAULT now(),
    enrich_status varchar(12)  NOT NULL DEFAULT 'PENDING',
    attempts      integer      NOT NULL DEFAULT 0,
    available_at  timestamptz  NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant, subject, turn_id)
);
CREATE INDEX intel_session ON intel_turn (tenant, subject, session_id, seq DESC);
CREATE INDEX intel_enrich_queue ON intel_turn (available_at) WHERE enrich_status IN ('PENDING','WORKING');
CREATE TABLE intel_memory
(
    tenant     varchar(120)     NOT NULL,
    subject    varchar(120)     NOT NULL,
    turn_id    uuid             NOT NULL,
    fact       text             NOT NULL,
    importance double precision NOT NULL,
    created_at timestamptz      NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant, subject, turn_id)
);
CREATE INDEX intel_recall ON intel_memory (tenant, subject, created_at DESC);
CREATE TABLE intel_summary
(
    tenant     varchar(120) NOT NULL,
    subject    varchar(120) NOT NULL,
    session_id uuid         NOT NULL,
    value      text         NOT NULL,
    source_seq bigint       NOT NULL,
    PRIMARY KEY (tenant, subject, session_id)
);
CREATE TABLE intel_profile
(
    tenant     varchar(120) NOT NULL,
    subject    varchar(120) NOT NULL,
    field_name varchar(64)  NOT NULL,
    value      varchar(180) NOT NULL,
    source_seq bigint       NOT NULL,
    PRIMARY KEY (tenant, subject, field_name)
);
