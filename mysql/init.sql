-- 一次性初始化脚本：用于新建平台数据库，已包含全部字段和索引。
-- CREATE TABLE IF NOT EXISTS 不会更新既有旧表结构。
-- MySQL 8.4 / InnoDB
-- Platform metadata only. Apply to MySQL, leaving Doris tables and the sales database untouched.
-- The application sends DATETIME values in UTC and stores business dates separately.
CREATE DATABASE IF NOT EXISTS doris_job_platform
    CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_cs;

USE doris_job_platform;

CREATE TABLE IF NOT EXISTS job_definition (
    job_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    job_name VARCHAR(256) NOT NULL,
    owner_id VARCHAR(128) NOT NULL,
    description TEXT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (job_id),
    KEY ix_job_definition_name (job_name),
    KEY ix_job_created (created_at, job_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS job_version (
    version_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    job_id BIGINT UNSIGNED NOT NULL,
    version_no INT UNSIGNED NULL COMMENT '发布成功后分配，验证草稿为空',
    compute_sql LONGTEXT NOT NULL,
    definition_mode ENUM('TEMPLATE', 'FULL_SQL') NOT NULL DEFAULT 'TEMPLATE'
        COMMENT '模板或完整 CREATE JOB SQL',
    native_job_sql LONGTEXT NULL
        COMMENT '完整语句模式的原始 SQL；compute_sql 保存解析出的计算查询',
    schedule_config JSON NOT NULL,
    execution_timezone VARCHAR(64) NOT NULL,
    business_date_column VARCHAR(128) NOT NULL DEFAULT 'dt'
        COMMENT '回填所用业务日期字段，验证时核对 Doris 元数据',
    content_hash BINARY(32) NOT NULL COMMENT 'SHA-256 of the version content',
    validation_status ENUM('DRAFT', 'VALIDATED', 'INVALID') NOT NULL DEFAULT 'DRAFT',
    validation_result JSON NULL,
    created_by VARCHAR(128) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    published_at DATETIME(6) NULL,
    tags_snapshot JSON NULL COMMENT '发布时的标签 ID 与名称快照',
    publish_note TEXT NULL COMMENT '本次发布或回滚原因，由用户填写',
    PRIMARY KEY (version_id),
    UNIQUE KEY uq_job_version_no (job_id, version_no),
    UNIQUE KEY uq_job_version_owner (job_id, version_id),
    KEY ix_version_history (job_id, created_at, version_id),
    CONSTRAINT fk_version_job FOREIGN KEY (job_id) REFERENCES job_definition (job_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS target_binding (
    target_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    job_id BIGINT UNSIGNED NOT NULL,
    cluster_id VARCHAR(64) NOT NULL,
    catalog_name VARCHAR(128) NOT NULL DEFAULT 'internal',
    db_name VARCHAR(128) NOT NULL,
    table_name VARCHAR(256) NOT NULL,
    environment ENUM('TEST', 'PROD') NOT NULL,
    doris_table_id BIGINT UNSIGNED NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (target_id),
    -- 历史任务可保留同表绑定；同一目标的在途写入由单实例服务统一协调。
    UNIQUE KEY uq_target_name (cluster_id, catalog_name, db_name, table_name, job_id),
    UNIQUE KEY uq_target_binding_scope (target_id, job_id, cluster_id),
    CONSTRAINT fk_target_job FOREIGN KEY (job_id) REFERENCES job_definition (job_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS doris_job_binding (
    binding_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    target_id BIGINT UNSIGNED NOT NULL,
    job_id BIGINT UNSIGNED NOT NULL,
    version_id BIGINT UNSIGNED NOT NULL,
    cluster_id VARCHAR(64) NOT NULL,
    doris_job_id BIGINT UNSIGNED NOT NULL,
    doris_job_name VARCHAR(256) NOT NULL,
    staging_table VARCHAR(576) NULL,
    doris_created_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    retired_at DATETIME(6) NULL,
    PRIMARY KEY (binding_id),
    UNIQUE KEY uq_native_job (cluster_id, doris_job_id),
    UNIQUE KEY uq_binding_target (target_id, binding_id),
    KEY ix_binding_version (version_id),
    CONSTRAINT fk_binding_target FOREIGN KEY (target_id, job_id, cluster_id)
        REFERENCES target_binding (target_id, job_id, cluster_id),
    CONSTRAINT fk_binding_version FOREIGN KEY (job_id, version_id)
        REFERENCES job_version (job_id, version_id)
) ENGINE=InnoDB;

-- A row is present only while a binding is active. Resolve the active version through the binding.
CREATE TABLE IF NOT EXISTS target_activation (
    target_id BIGINT UNSIGNED NOT NULL,
    binding_id BIGINT UNSIGNED NOT NULL,
    activated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (target_id),
    CONSTRAINT fk_activation_binding FOREIGN KEY (target_id, binding_id)
        REFERENCES doris_job_binding (target_id, binding_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS operation_request (
    request_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    cluster_id VARCHAR(64) NOT NULL,
    actor_id VARCHAR(128) NOT NULL,
    idempotency_key VARBINARY(128) NOT NULL,
    payload_hash BINARY(32) NOT NULL COMMENT 'SHA-256 of the canonical confirmed request',
    operation_type VARCHAR(40) NOT NULL,
    target_id BIGINT UNSIGNED NULL,
    target_table VARCHAR(576) NULL COMMENT 'Qualified name snapshot for history and filtering',
    doris_job_id BIGINT UNSIGNED NULL,
    request_payload JSON NOT NULL,
    platform_job_id VARCHAR(64) GENERATED ALWAYS AS
        (JSON_UNQUOTE(JSON_EXTRACT(request_payload, '$.jobId'))) STORED,
    status ENUM('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'PENDING_CONFIRMATION', 'STOPPED')
        NOT NULL DEFAULT 'QUEUED',
    error_message TEXT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    finished_at DATETIME(6) NULL,
    PRIMARY KEY (request_id),
    UNIQUE KEY uq_operation_idempotency (cluster_id, actor_id, idempotency_key),
    KEY ix_operation_target_time (cluster_id, target_table, created_at, request_id),
    KEY ix_operation_job_time (cluster_id, doris_job_id, created_at, request_id),
    KEY ix_operation_queue (status, created_at, request_id),
    KEY ix_operation_owner (platform_job_id, status, created_at, request_id),
    KEY ix_operation_type_time (operation_type, created_at, request_id),
    KEY ix_operation_status_type (status, operation_type, created_at, request_id),
    KEY ix_operation_finished (operation_type, finished_at, created_at, request_id),
    CONSTRAINT fk_operation_target FOREIGN KEY (target_id) REFERENCES target_binding (target_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS operation_step (
    step_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    request_id BIGINT UNSIGNED NOT NULL,
    step_code VARCHAR(64) NOT NULL,
    attempt_no INT UNSIGNED NOT NULL DEFAULT 1,
    sql_snapshot LONGTEXT NULL COMMENT 'SQL prepared for this step, with sensitive values masked',
    doris_label VARCHAR(128) NULL,
    evidence JSON NULL COMMENT 'Before and after state, table or partition IDs, and result details',
    status ENUM('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'PENDING_CONFIRMATION')
        NOT NULL DEFAULT 'QUEUED',
    error_message TEXT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    submitted_at DATETIME(6) NULL,
    finished_at DATETIME(6) NULL,
    PRIMARY KEY (step_id),
    UNIQUE KEY uq_operation_step_attempt (request_id, step_code, attempt_no),
    CONSTRAINT fk_step_request FOREIGN KEY (request_id) REFERENCES operation_request (request_id),
    CONSTRAINT ck_step_attempt CHECK (attempt_no > 0)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS backfill_request (
    request_id BIGINT UNSIGNED NOT NULL,
    source_version_id BIGINT UNSIGNED NOT NULL,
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
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS backfill_attempt (
    attempt_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    request_id BIGINT UNSIGNED NOT NULL,
    unit_key VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'YYYY-MM-DD；批次请求仍按业务日保存独立尝试',
    attempt_no INT UNSIGNED NOT NULL,
    cluster_id VARCHAR(64) NOT NULL,
    db_name VARCHAR(128) NOT NULL,
    label VARCHAR(128) NOT NULL,
    sql_snapshot LONGTEXT NOT NULL,
    evidence JSON NULL COMMENT 'Doris load outcome and partition replacement evidence',
    status ENUM('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'PENDING_CONFIRMATION', 'STOPPED')
        NOT NULL DEFAULT 'QUEUED',
    error_message TEXT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    submitted_at DATETIME(6) NULL,
    finished_at DATETIME(6) NULL,
    PRIMARY KEY (attempt_id),
    UNIQUE KEY uq_backfill_unit_attempt (request_id, unit_key, attempt_no),
    UNIQUE KEY uq_backfill_doris_label (cluster_id, db_name, label),
    UNIQUE KEY uq_backfill_attempt_request (request_id, attempt_id),
    CONSTRAINT fk_attempt_backfill FOREIGN KEY (request_id) REFERENCES backfill_request (request_id),
    CONSTRAINT ck_backfill_attempt CHECK (attempt_no > 0)
) ENGINE=InnoDB;

-- The status and completion time of a partition are read from its current attempt.
-- Batch requests retain independent attempts for each business date.
CREATE TABLE IF NOT EXISTS backfill_partition (
    request_id BIGINT UNSIGNED NOT NULL,
    biz_date DATE NOT NULL,
    partition_name VARCHAR(128) NOT NULL,
    current_attempt_id BIGINT UNSIGNED NULL,
    PRIMARY KEY (request_id, biz_date, partition_name),
    CONSTRAINT fk_partition_backfill FOREIGN KEY (request_id) REFERENCES backfill_request (request_id),
    CONSTRAINT fk_partition_attempt FOREIGN KEY (request_id, current_attempt_id)
        REFERENCES backfill_attempt (request_id, attempt_id)
) ENGINE=InnoDB;

-- Native Task history must remain readable after its Job is dropped, including unmanaged Jobs.
CREATE TABLE IF NOT EXISTS doris_task_snapshot (
    cluster_id VARCHAR(64) NOT NULL,
    doris_job_id BIGINT UNSIGNED NOT NULL,
    doris_task_id BIGINT UNSIGNED NOT NULL,
    doris_job_name VARCHAR(256) NULL,
    target_table VARCHAR(576) NULL,
    native_status VARCHAR(40) NULL,
    doris_label VARCHAR(128) NULL,
    native_created_at DATETIME(6) NULL,
    native_finished_at DATETIME(6) NULL,
    error_message TEXT NULL,
    native_fields JSON NULL,
    synced_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (cluster_id, doris_job_id, doris_task_id),
    KEY ix_task_target_time (cluster_id, target_table, native_created_at, doris_task_id),
    KEY ix_task_job_time (cluster_id, doris_job_id, native_created_at, doris_task_id),
    KEY ix_task_created (native_created_at, doris_job_id, doris_task_id),
    KEY ix_task_status_time (native_status, native_created_at, doris_job_id),
    KEY ix_task_finished (native_finished_at, native_created_at, doris_job_id, doris_task_id)
) ENGINE=InnoDB;

-- Preserve the request association until Doris confirms a terminal result.
-- Lease expiry permits reconciliation of the same request, not a new conflicting write.
CREATE TABLE IF NOT EXISTS job_action_guard (
    cluster_id VARCHAR(64) NOT NULL,
    doris_job_id BIGINT UNSIGNED NOT NULL,
    request_id BIGINT UNSIGNED NULL,
    worker_id VARCHAR(128) NULL,
    lease_expires_at DATETIME(6) NULL,
    lease_version BIGINT UNSIGNED NOT NULL DEFAULT 0,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (cluster_id, doris_job_id),
    CONSTRAINT fk_job_guard_request FOREIGN KEY (request_id) REFERENCES operation_request (request_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS target_write_guard (
    target_id BIGINT UNSIGNED NOT NULL,
    request_id BIGINT UNSIGNED NULL,
    worker_id VARCHAR(128) NULL,
    lease_expires_at DATETIME(6) NULL,
    lease_version BIGINT UNSIGNED NOT NULL DEFAULT 0,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (target_id),
    CONSTRAINT fk_target_guard_target FOREIGN KEY (target_id) REFERENCES target_binding (target_id),
    CONSTRAINT fk_target_guard_request FOREIGN KEY (request_id) REFERENCES operation_request (request_id)
) ENGINE=InnoDB;

-- 任务分类标签由平台管理，不写入 Doris 原生 Job 定义。
CREATE TABLE IF NOT EXISTS tag_definition (
    tag_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    tag_name VARCHAR(40) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (tag_id),
    UNIQUE KEY uq_tag_name (tag_name)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS job_tag (
    job_id BIGINT UNSIGNED NOT NULL,
    tag_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (job_id, tag_id),
    KEY ix_tag_job (tag_id, job_id),
    CONSTRAINT fk_job_tag_job FOREIGN KEY (job_id) REFERENCES job_definition (job_id),
    CONSTRAINT fk_job_tag_tag FOREIGN KEY (tag_id) REFERENCES tag_definition (tag_id)
) ENGINE=InnoDB;


CREATE TABLE IF NOT EXISTS daily_overview_snapshot (
    snapshot_id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    business_date DATE NOT NULL,
    captured_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    snapshot_json JSON NOT NULL,
    PRIMARY KEY (snapshot_id),
    UNIQUE KEY uq_daily_overview_date (business_date)
);

-- Runtime state and paged overview detail, also created by application startup for old databases.
CREATE TABLE IF NOT EXISTS job_runtime_state (
    native_id BIGINT NOT NULL,
    status VARCHAR(40) NOT NULL,
    checked_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (native_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS overview_job_detail (
    snapshot_id BIGINT NOT NULL,
    ordinal_no INT NOT NULL,
    job_id VARCHAR(64) NULL,
    name VARCHAR(256) NULL,
    target VARCHAR(576) NULL,
    status VARCHAR(40) NULL,
    has_data VARCHAR(16) NULL,
    row_json LONGTEXT NOT NULL,
    PRIMARY KEY (snapshot_id, ordinal_no)
) ENGINE=InnoDB;
