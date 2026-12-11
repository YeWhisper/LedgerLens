CREATE TABLE workbench_account (
    username       varchar(120) PRIMARY KEY,
    tenant_id      varchar(120) NOT NULL,
    password_hash  varchar(100) NOT NULL,
    role_name      varchar(16) NOT NULL CHECK (role_name IN ('analyst', 'reviewer', 'operator')),
    enabled        boolean NOT NULL DEFAULT true,
    failures       integer NOT NULL DEFAULT 0 CHECK (failures BETWEEN 0 AND 4),
    locked_until   timestamptz
);
