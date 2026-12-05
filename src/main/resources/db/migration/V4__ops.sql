CREATE TABLE ops_asset
(
    tenant    varchar(120) NOT NULL,
    kind      varchar(16)  NOT NULL,
    name      varchar(96)  NOT NULL,
    source    varchar(8)   NOT NULL DEFAULT 'LOCAL' CHECK (source IN ('LOCAL', 'HUB')),
    revision  bigint       NOT NULL DEFAULT 0,
    latest    integer      NOT NULL DEFAULT 0,
    stable    integer,
    candidate integer,
    rollout   integer      NOT NULL DEFAULT 0 CHECK (rollout BETWEEN 0 AND 100),
    PRIMARY KEY (tenant, kind, name),
    CHECK ((candidate IS NULL AND rollout = 0) OR (candidate IS NOT NULL AND rollout BETWEEN 1 AND 99))
);
CREATE TABLE ops_version
(
    tenant  varchar(120) NOT NULL,
    kind    varchar(16)  NOT NULL,
    name    varchar(96)  NOT NULL,
    version integer      NOT NULL CHECK (version > 0),
    body    jsonb        NOT NULL,
    author  varchar(120) NOT NULL,
    created timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant, kind, name, version),
    FOREIGN KEY (tenant, kind, name) REFERENCES ops_asset
);
ALTER TABLE ops_asset
    ADD FOREIGN KEY (tenant, kind, name, stable) REFERENCES ops_version;
ALTER TABLE ops_asset
    ADD FOREIGN KEY (tenant, kind, name, candidate) REFERENCES ops_version;

CREATE TABLE ops_release
(
    tenant   varchar(120) NOT NULL,
    kind     varchar(16)  NOT NULL,
    name     varchar(96)  NOT NULL,
    revision bigint       NOT NULL,
    action   varchar(12)  NOT NULL,
    version  integer,
    percent  integer      NOT NULL,
    actor    varchar(120) NOT NULL,
    reason   varchar(300) NOT NULL,
    created  timestamptz  NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant, kind, name, revision),
    FOREIGN KEY (tenant, kind, name) REFERENCES ops_asset
);
