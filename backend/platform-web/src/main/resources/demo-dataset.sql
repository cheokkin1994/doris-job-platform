CREATE TABLE IF NOT EXISTS metric_dataset (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(64) NULL UNIQUE,
    name VARCHAR(128) NULL UNIQUE,
    source_db VARCHAR(128) NULL,
    source_table VARCHAR(128) NULL,
    source_kind VARCHAR(32) NOT NULL,
    grain VARCHAR(256) NOT NULL,
    owner_name VARCHAR(128) NOT NULL,
    description VARCHAR(1000) NOT NULL,
    frequency VARCHAR(64) NOT NULL,
    partition_column VARCHAR(128),
    partition_mode VARCHAR(16) NOT NULL,
    start_day DATE,
    end_day DATE,
    schema_hash CHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    updated_by VARCHAR(128) NOT NULL,
    deleted_at DATETIME(6) NULL,
    verified_at DATETIME(6) NOT NULL,
    UNIQUE (source_db, source_table)
);

CREATE TABLE IF NOT EXISTS metric_dataset_field (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    dataset_id BIGINT NOT NULL,
    column_name VARCHAR(256) NOT NULL,
    source_type VARCHAR(1024) NOT NULL,
    source_comment TEXT NOT NULL,
    label VARCHAR(256) NOT NULL,
    ordinal_no INT NOT NULL,
    can_calc BOOLEAN NOT NULL,
    can_group BOOLEAN NOT NULL,
    can_filter BOOLEAN NOT NULL,
    active BOOLEAN NOT NULL,
    UNIQUE (dataset_id,column_name),
    FOREIGN KEY (dataset_id) REFERENCES metric_dataset(id)
);

CREATE TABLE IF NOT EXISTS metric_dataset_schema_history (
    dataset_id BIGINT NOT NULL,
    dataset_revision BIGINT NOT NULL,
    schema_hash CHAR(64) NOT NULL,
    snapshot_json LONGTEXT NOT NULL,
    diff_json LONGTEXT NOT NULL,
    actor VARCHAR(128) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (dataset_id,dataset_revision),
    FOREIGN KEY (dataset_id) REFERENCES metric_dataset(id)
);

-- Direct references recorded by the metric version writer in the same metadata transaction.
CREATE TABLE IF NOT EXISTS metric_dataset_usage (
    dataset_id BIGINT NOT NULL,
    metric_code VARCHAR(64) NOT NULL,
    metric_name VARCHAR(128) NOT NULL,
    version_label VARCHAR(32) NOT NULL,
    live BOOLEAN NOT NULL,
    column_name VARCHAR(256) NOT NULL,
    usage_kind VARCHAR(24) NOT NULL,
    PRIMARY KEY (dataset_id,metric_code,version_label,column_name,usage_kind),
    FOREIGN KEY (dataset_id) REFERENCES metric_dataset(id)
);

-- Upgrade existing file-based H2 demos as well as fresh databases.
ALTER TABLE metric_dataset ADD COLUMN IF NOT EXISTS deleted_at DATETIME(6) NULL;
ALTER TABLE metric_dataset ALTER COLUMN code DROP NOT NULL;
ALTER TABLE metric_dataset ALTER COLUMN name DROP NOT NULL;
ALTER TABLE metric_dataset ALTER COLUMN source_db DROP NOT NULL;
ALTER TABLE metric_dataset ALTER COLUMN source_table DROP NOT NULL;
