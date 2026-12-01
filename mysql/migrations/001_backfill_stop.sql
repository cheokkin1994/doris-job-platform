-- Run against the existing platform database before starting the new JAR.
-- Additive enum extension; existing data and status names are retained.
ALTER TABLE operation_request MODIFY COLUMN status
    ENUM('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'PENDING_CONFIRMATION', 'STOPPED')
    NOT NULL DEFAULT 'QUEUED';
ALTER TABLE backfill_attempt MODIFY COLUMN status
    ENUM('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'PENDING_CONFIRMATION', 'STOPPED')
    NOT NULL DEFAULT 'QUEUED';
