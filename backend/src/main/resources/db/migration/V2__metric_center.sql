-- Run in the platform metadata database.
CREATE TABLE metric_domain (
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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

-- Archived datasets keep their ID and history. NULL releases all three unique keys.
CREATE TABLE metric_dataset (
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
    verified_at DATETIME(6) NOT NULL,
    deleted_at DATETIME(6) NULL,
    UNIQUE (source_db, source_table)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE metric_dataset_field (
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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE metric_dataset_schema_history (
    dataset_id BIGINT NOT NULL,
    dataset_revision BIGINT NOT NULL,
    schema_hash CHAR(64) NOT NULL,
    snapshot_json LONGTEXT NOT NULL,
    diff_json LONGTEXT NOT NULL,
    actor VARCHAR(128) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (dataset_id,dataset_revision),
    FOREIGN KEY (dataset_id) REFERENCES metric_dataset(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

-- Direct references recorded by the metric version writer in the same metadata transaction.
CREATE TABLE metric_dataset_usage (
    dataset_id BIGINT NOT NULL,
    metric_code VARCHAR(64) NOT NULL,
    metric_name VARCHAR(128) NOT NULL,
    version_label VARCHAR(32) NOT NULL,
    live BOOLEAN NOT NULL,
    column_name VARCHAR(256) NOT NULL,
    usage_kind VARCHAR(24) NOT NULL,
    PRIMARY KEY (dataset_id,metric_code,version_label,column_name,usage_kind),
    FOREIGN KEY (dataset_id) REFERENCES metric_dataset(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

-- Archived definitions keep their ID. NULL releases both unique keys.
CREATE TABLE metric_definition (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(64) NULL UNIQUE,
    domain_id BIGINT NOT NULL,
    name VARCHAR(128) NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    updated_by VARCHAR(128) NOT NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    deleted_at DATETIME(6) NULL,
    UNIQUE (domain_id, name),
    FOREIGN KEY (domain_id) REFERENCES metric_domain(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE metric_version (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    metric_id BIGINT NOT NULL,
    version_label VARCHAR(32) NOT NULL,
    dataset_id BIGINT NULL,
    dataset_revision BIGINT NULL,
    config_json LONGTEXT NOT NULL,
    UNIQUE (metric_id, version_label),
    FOREIGN KEY (metric_id) REFERENCES metric_definition(id),
    FOREIGN KEY (dataset_id) REFERENCES metric_dataset(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

ALTER TABLE tag_definition ADD COLUMN tag_scope VARCHAR(12) NOT NULL DEFAULT 'COMMON';

CREATE TABLE metric_tag (
    metric_id BIGINT NOT NULL,
    tag_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (metric_id, tag_id),
    FOREIGN KEY (metric_id) REFERENCES metric_definition(id) ON DELETE CASCADE,
    FOREIGN KEY (tag_id) REFERENCES tag_definition(tag_id)
) ENGINE=InnoDB;

CREATE TABLE metric_release (
    metric_id BIGINT NOT NULL,
    version_no INT NOT NULL,
    draft_revision BIGINT NOT NULL,
    request_key VARCHAR(36) NOT NULL,
    snapshot_json LONGTEXT NOT NULL,
    dataset_json LONGTEXT NOT NULL,
    published_by VARCHAR(128) NOT NULL,
    published_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    publish_note VARCHAR(500) NOT NULL,
    PRIMARY KEY (metric_id,version_no),
    UNIQUE (metric_id,draft_revision),
    UNIQUE (metric_id,request_key),
    FOREIGN KEY (metric_id) REFERENCES metric_definition(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE metric_current (
    metric_id BIGINT PRIMARY KEY,
    version_no INT NOT NULL,
    clean_revision BIGINT NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    code VARCHAR(64) NOT NULL UNIQUE,
    domain_id BIGINT NOT NULL,
    name VARCHAR(128) NOT NULL,
    UNIQUE (domain_id,name),
    FOREIGN KEY (metric_id,version_no) REFERENCES metric_release(metric_id,version_no),
    FOREIGN KEY (domain_id) REFERENCES metric_domain(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_as_cs;

CREATE TABLE metric_live_tag (
    metric_id BIGINT NOT NULL,
    tag_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (metric_id,tag_id),
    FOREIGN KEY (metric_id) REFERENCES metric_current(metric_id),
    FOREIGN KEY (tag_id) REFERENCES tag_definition(tag_id)
) ENGINE=InnoDB;

CREATE TABLE metric_graph_lock (id INT PRIMARY KEY) ENGINE=InnoDB;
INSERT INTO metric_graph_lock(id) VALUES (1);

CREATE TABLE metric_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    metric_id BIGINT NOT NULL,
    version_no INT NOT NULL,
    action_name VARCHAR(24) NOT NULL,
    actor VARCHAR(128) NOT NULL,
    details LONGTEXT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (metric_id) REFERENCES metric_definition(id)
) ENGINE=InnoDB;
