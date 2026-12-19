ALTER TABLE table_change ADD COLUMN previous_job BIGINT;
ALTER TABLE table_change ADD COLUMN doris_job_id BIGINT;
ALTER TABLE table_change ADD COLUMN progress VARCHAR(128);
CREATE INDEX ix_table_change_pending ON table_change(state,created_at);
