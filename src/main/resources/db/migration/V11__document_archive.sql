-- 与文档同事务写入待归档原文，向对象存储传输时使用可重试租约。
CREATE TABLE document_archive
(
    document_id  uuid PRIMARY KEY REFERENCES gw_document (id),
    bytes        bytea,
    state        text        NOT NULL CHECK (state IN ('PENDING', 'UPLOADING', 'STORED')),
    attempt      integer     NOT NULL DEFAULT 0,
    available_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX document_archive_queue ON document_archive (available_at) WHERE state <> 'STORED';
