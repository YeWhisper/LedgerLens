-- 仅在已安装 pgvector 的 PostgreSQL 上，以迁移角色执行。与 /v1/embeddings 输出向量的维度保持一致。
CREATE EXTENSION IF NOT EXISTS vector;
ALTER TABLE intel_memory ADD COLUMN IF NOT EXISTS embedding vector(1024);
CREATE INDEX IF NOT EXISTS intel_memory_cosine ON intel_memory USING hnsw (embedding vector_cosine_ops);
