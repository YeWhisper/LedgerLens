-- 每轮单独固化实际使用的估值及条款，历史对话不随知识库更新而改变。
ALTER TABLE gw_run ADD COLUMN investigation jsonb;

CREATE INDEX research_baseline ON research_run
    (tenant, owner_id, (result->>'portfolio'), (result->>'currency'), (result->>'asOf') DESC, created_at DESC, id DESC)
    WHERE status = 'APPROVED' AND result->>'concentration' IS NOT NULL AND result->>'overview' IS NOT NULL;
