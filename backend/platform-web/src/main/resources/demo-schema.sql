-- H2 本地演示专用结构；正式 MySQL 由 Flyway 管理。









CREATE TABLE IF NOT EXISTS job_definition (
    job_id BIGINT  NOT NULL AUTO_INCREMENT,
    job_name VARCHAR(256) NOT NULL,
    owner_id VARCHAR(128) NOT NULL,
    description TEXT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (job_id)
);

CREATE TABLE IF NOT EXISTS job_version (
    version_id BIGINT  NOT NULL AUTO_INCREMENT,
    job_id BIGINT  NOT NULL,
    version_no INT NULL,
    compute_sql LONGTEXT NOT NULL,
    definition_mode ENUM('TEMPLATE', 'FULL_SQL') NOT NULL DEFAULT 'TEMPLATE',
    native_job_sql LONGTEXT NULL,
    schedule_config LONGTEXT NOT NULL,
    execution_timezone VARCHAR(64) NOT NULL,
    business_date_column VARCHAR(128) NOT NULL DEFAULT 'dt',
    content_hash BINARY(32) NOT NULL,
    validation_status ENUM('DRAFT', 'VALIDATED', 'INVALID') NOT NULL DEFAULT 'DRAFT',
    validation_result LONGTEXT NULL,
    created_by VARCHAR(128) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    published_at DATETIME(6) NULL,
    tags_snapshot LONGTEXT NULL,
    publish_note TEXT NULL,
    PRIMARY KEY (version_id),
    CONSTRAINT uq_job_version_no UNIQUE (job_id, version_no),
    CONSTRAINT fk_version_job FOREIGN KEY (job_id) REFERENCES job_definition (job_id)
);

-- Upgrade existing demo files without renumbering published history.
ALTER TABLE job_version ALTER COLUMN version_no DROP NOT NULL;
UPDATE job_version SET version_no=NULL WHERE published_at IS NULL;

CREATE TABLE IF NOT EXISTS target_binding (
    target_id BIGINT  NOT NULL AUTO_INCREMENT,
    job_id BIGINT  NOT NULL,
    cluster_id VARCHAR(64) NOT NULL,
    catalog_name VARCHAR(128) NOT NULL DEFAULT 'internal',
    db_name VARCHAR(128) NOT NULL,
    table_name VARCHAR(256) NOT NULL,
    environment ENUM('TEST', 'PROD') NOT NULL,
    doris_table_id BIGINT  NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (target_id),
    CONSTRAINT fk_target_job FOREIGN KEY (job_id) REFERENCES job_definition (job_id)
);

CREATE TABLE IF NOT EXISTS doris_job_binding (
    binding_id BIGINT  NOT NULL AUTO_INCREMENT,
    target_id BIGINT  NOT NULL,
    job_id BIGINT  NOT NULL,
    version_id BIGINT  NOT NULL,
    cluster_id VARCHAR(64) NOT NULL,
    doris_job_id BIGINT  NOT NULL,
    doris_job_name VARCHAR(256) NOT NULL,
    staging_table VARCHAR(576) NULL,
    doris_created_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    retired_at DATETIME(6) NULL,
    PRIMARY KEY (binding_id),
    CONSTRAINT fk_binding_target FOREIGN KEY (target_id, job_id, cluster_id)
        REFERENCES target_binding (target_id, job_id, cluster_id),
    CONSTRAINT fk_binding_version FOREIGN KEY (job_id, version_id)
        REFERENCES job_version (job_id, version_id)
);


CREATE TABLE IF NOT EXISTS target_activation (
    target_id BIGINT  NOT NULL,
    binding_id BIGINT  NOT NULL,
    activated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (target_id),
    CONSTRAINT fk_activation_binding FOREIGN KEY (target_id, binding_id)
        REFERENCES doris_job_binding (target_id, binding_id)
);

CREATE TABLE IF NOT EXISTS operation_request (
    request_id BIGINT  NOT NULL AUTO_INCREMENT,
    cluster_id VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARBINARY(128) NOT NULL,
    payload_hash BINARY(32) NOT NULL,
    operation_type VARCHAR(40) NOT NULL,
    target_id BIGINT  NULL,
    target_table VARCHAR(576) NULL,
    doris_job_id BIGINT  NULL,
    request_payload LONGTEXT NOT NULL,
    status ENUM('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'PENDING_CONFIRMATION', 'STOPPED')
        NOT NULL DEFAULT 'QUEUED',
    error_message TEXT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    finished_at DATETIME(6) NULL,
    PRIMARY KEY (request_id),
    CONSTRAINT fk_operation_target FOREIGN KEY (target_id) REFERENCES target_binding (target_id)
);

CREATE TABLE IF NOT EXISTS operation_step (
    step_id BIGINT  NOT NULL AUTO_INCREMENT,
    request_id BIGINT  NOT NULL,
    step_code VARCHAR(64) NOT NULL,
    attempt_no INT  NOT NULL DEFAULT 1,
    sql_snapshot LONGTEXT NULL,
    doris_label VARCHAR(128) NULL,
    evidence LONGTEXT NULL,
    status ENUM('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'PENDING_CONFIRMATION')
        NOT NULL DEFAULT 'QUEUED',
    error_message TEXT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    submitted_at DATETIME(6) NULL,
    finished_at DATETIME(6) NULL,
    PRIMARY KEY (step_id),
    CONSTRAINT uq_operation_step_attempt UNIQUE (request_id, step_code, attempt_no),
    CONSTRAINT fk_step_request FOREIGN KEY (request_id) REFERENCES operation_request (request_id),
    CONSTRAINT ck_step_attempt CHECK (attempt_no > 0)
);

CREATE TABLE IF NOT EXISTS backfill_request (
    request_id BIGINT  NOT NULL,
    source_version_id BIGINT  NOT NULL,
    template_sql LONGTEXT NOT NULL,
    sql_diff MEDIUMTEXT NULL,
    template_mode ENUM('SINGLE_DAY', 'DATE_RANGE') NOT NULL,
    execution_mode ENUM('DAILY', 'BATCH') NOT NULL,
    start_date DATE NOT NULL,
    end_date_exclusive DATE NOT NULL,
    preview_hash BINARY(32) NOT NULL,
    PRIMARY KEY (request_id),
    CONSTRAINT fk_backfill_request FOREIGN KEY (request_id) REFERENCES operation_request (request_id),
    CONSTRAINT fk_backfill_version FOREIGN KEY (source_version_id) REFERENCES job_version (version_id),
    CONSTRAINT ck_backfill_range CHECK (end_date_exclusive > start_date)
);

CREATE TABLE IF NOT EXISTS backfill_attempt (
    attempt_id BIGINT  NOT NULL AUTO_INCREMENT,
    request_id BIGINT  NOT NULL,
    unit_key VARCHAR(16) NOT NULL,
    attempt_no INT  NOT NULL,
    cluster_id VARCHAR(64) NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    label VARCHAR(128) NOT NULL,
    sql_snapshot LONGTEXT NOT NULL,
    evidence LONGTEXT NULL,
    status ENUM('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'PENDING_CONFIRMATION', 'STOPPED')
        NOT NULL DEFAULT 'QUEUED',
    error_message TEXT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    submitted_at DATETIME(6) NULL,
    finished_at DATETIME(6) NULL,
    PRIMARY KEY (attempt_id),
    CONSTRAINT fk_attempt_backfill FOREIGN KEY (request_id) REFERENCES backfill_request (request_id),
    CONSTRAINT ck_backfill_attempt CHECK (attempt_no > 0)
);



CREATE TABLE IF NOT EXISTS backfill_partition (
    request_id BIGINT  NOT NULL,
    biz_date DATE NOT NULL,
    partition_name VARCHAR(128) NOT NULL,
    current_attempt_id BIGINT  NULL,
    PRIMARY KEY (request_id, biz_date, partition_name),
    CONSTRAINT fk_partition_backfill FOREIGN KEY (request_id) REFERENCES backfill_request (request_id),
    CONSTRAINT fk_partition_attempt FOREIGN KEY (request_id, current_attempt_id)
        REFERENCES backfill_attempt (request_id, attempt_id)
);


CREATE TABLE IF NOT EXISTS doris_task_snapshot (
    cluster_id VARCHAR(64) NOT NULL,
    doris_job_id BIGINT  NOT NULL,
    doris_task_id BIGINT  NOT NULL,
    doris_job_name VARCHAR(256) NULL,
    target_table VARCHAR(576) NULL,
    native_status VARCHAR(40) NULL,
    doris_label VARCHAR(128) NULL,
    native_created_at DATETIME(6) NULL,
    native_finished_at DATETIME(6) NULL,
    error_message TEXT NULL,
    native_fields LONGTEXT NULL,
    synced_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (cluster_id, doris_job_id, doris_task_id)
);



CREATE TABLE IF NOT EXISTS job_action_guard (
    cluster_id VARCHAR(64) NOT NULL,
    doris_job_id BIGINT  NOT NULL,
    request_id BIGINT  NULL,
    worker_id VARCHAR(128) NULL,
    lease_expires_at DATETIME(6) NULL,
    lease_version BIGINT  NOT NULL DEFAULT 0,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (cluster_id, doris_job_id),
    CONSTRAINT fk_job_guard_request FOREIGN KEY (request_id) REFERENCES operation_request (request_id)
);

CREATE TABLE IF NOT EXISTS target_write_guard (
    target_id BIGINT  NOT NULL,
    request_id BIGINT  NULL,
    worker_id VARCHAR(128) NULL,
    lease_expires_at DATETIME(6) NULL,
    lease_version BIGINT  NOT NULL DEFAULT 0,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (target_id),
    CONSTRAINT fk_target_guard_target FOREIGN KEY (target_id) REFERENCES target_binding (target_id),
    CONSTRAINT fk_target_guard_request FOREIGN KEY (request_id) REFERENCES operation_request (request_id)
);


CREATE TABLE IF NOT EXISTS tag_definition (
    tag_id BIGINT  NOT NULL AUTO_INCREMENT,
    tag_name VARCHAR(40) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tag_id)
);

CREATE TABLE IF NOT EXISTS job_tag (
    job_id BIGINT  NOT NULL,
    tag_id BIGINT  NOT NULL,
    PRIMARY KEY (job_id, tag_id),
    CONSTRAINT fk_job_tag_job FOREIGN KEY (job_id) REFERENCES job_definition (job_id),
    CONSTRAINT fk_job_tag_tag FOREIGN KEY (tag_id) REFERENCES tag_definition (tag_id)
);

-- Add STOPPED to existing demo databases as well.
ALTER TABLE operation_request ALTER COLUMN status ENUM('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'PENDING_CONFIRMATION', 'STOPPED') DEFAULT 'QUEUED' NOT NULL;
ALTER TABLE backfill_attempt ALTER COLUMN status ENUM('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'PENDING_CONFIRMATION', 'STOPPED') DEFAULT 'QUEUED' NOT NULL;


CREATE TABLE IF NOT EXISTS daily_overview_snapshot (
    snapshot_id BIGINT NOT NULL AUTO_INCREMENT,
    business_date DATE NOT NULL,
    captured_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    snapshot_json LONGTEXT NOT NULL,
    PRIMARY KEY (snapshot_id),
    UNIQUE KEY uq_daily_overview_date (business_date)
);

CREATE TABLE IF NOT EXISTS metric_domain (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(64) NOT NULL UNIQUE,
    name VARCHAR(128) NOT NULL UNIQUE,
    department VARCHAR(128) NOT NULL,
    owner_name VARCHAR(128) NOT NULL,
    description VARCHAR(1000) NOT NULL DEFAULT '',
    sort_no INT NOT NULL,
    enabled BOOLEAN NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    created_by VARCHAR(128) NOT NULL,
    updated_by VARCHAR(128) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
