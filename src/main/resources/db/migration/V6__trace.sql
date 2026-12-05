ALTER TABLE gw_run
    ADD COLUMN parent_trace_id varchar(32);
ALTER TABLE gw_run
    ADD COLUMN parent_span_id varchar(16);
ALTER TABLE gw_run
    ADD COLUMN parent_sampled boolean;
