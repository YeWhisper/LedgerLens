CREATE INDEX research_history_by_owner ON research_run (tenant, owner_id, created_at DESC, id DESC);
CREATE INDEX research_history_by_tenant ON research_run (tenant, created_at DESC, id DESC);
ALTER TABLE research_run DROP CONSTRAINT research_run_workflow_check,
    ADD CONSTRAINT research_run_workflow_check CHECK (workflow IN ('REVIEW_PACKET','HOLDINGS_REVIEW'));
