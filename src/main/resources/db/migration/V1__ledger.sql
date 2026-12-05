CREATE TABLE snapshot
(
    tenant      varchar(120) NOT NULL,
    id          uuid         NOT NULL,
    payload     jsonb        NOT NULL,
    imported_by varchar(120) NOT NULL,
    created_at  timestamptz  NOT NULL DEFAULT now(),
    PRIMARY KEY (tenant, id)
);

CREATE TABLE research_run
(
    id           uuid PRIMARY KEY,
    tenant       varchar(120)  NOT NULL,
    owner_id     varchar(120)  NOT NULL,
    request_key  varchar(96)   NOT NULL,
    request_hash char(64)      NOT NULL,
    snapshot_id  uuid          NOT NULL,
    parent_id    uuid REFERENCES research_run (id),
    question     varchar(1500) NOT NULL,
    workflow     varchar(24) CHECK (workflow = 'REVIEW_PACKET'),
    status       varchar(16)   NOT NULL CHECK (status IN
                                               ('QUEUED', 'RUNNING', 'DRAFT', 'APPROVED', 'REJECTED', 'NEEDS_INPUT',
                                                'FAILED')),
    attempts     integer       NOT NULL DEFAULT 0,
    available_at timestamptz   NOT NULL DEFAULT now(),
    lease_until  timestamptz,
    result       jsonb,
    created_at   timestamptz   NOT NULL DEFAULT now(),
    UNIQUE (tenant, owner_id, request_key),
    FOREIGN KEY (tenant, snapshot_id) REFERENCES snapshot (tenant, id)
);
CREATE INDEX work_ready ON research_run (available_at, created_at) WHERE status = 'QUEUED';
CREATE INDEX work_expired ON research_run (lease_until) WHERE status = 'RUNNING';
CREATE INDEX active_by_tenant ON research_run (tenant) WHERE status IN ('RUNNING','QUEUED');
CREATE INDEX pending_review ON research_run (tenant, created_at, id) WHERE status='DRAFT';

CREATE TABLE run_event
(
    seq    bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id uuid         NOT NULL REFERENCES research_run (id),
    kind   varchar(48)  NOT NULL,
    actor  varchar(140) NOT NULL,
    detail varchar(512) NOT NULL DEFAULT '',
    at     timestamptz  NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX event_timeline ON run_event (run_id, seq);
