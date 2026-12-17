CREATE TABLE IF NOT EXISTS metric_definition (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    code VARCHAR(64) NOT NULL UNIQUE,
    domain_id BIGINT NOT NULL,
    name VARCHAR(128) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    updated_by VARCHAR(128) NOT NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE (domain_id, name),
    FOREIGN KEY (domain_id) REFERENCES metric_domain(id)
);

CREATE TABLE IF NOT EXISTS metric_version (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    metric_id BIGINT NOT NULL,
    version_label VARCHAR(32) NOT NULL,
    dataset_id BIGINT NOT NULL,
    dataset_revision BIGINT NOT NULL,
    config_json LONGTEXT NOT NULL,
    UNIQUE (metric_id, version_label),
    FOREIGN KEY (metric_id) REFERENCES metric_definition(id),
    FOREIGN KEY (dataset_id) REFERENCES metric_dataset(id)
);
CREATE TABLE IF NOT EXISTS metric_release (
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
);

CREATE TABLE IF NOT EXISTS metric_current (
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
);

CREATE TABLE IF NOT EXISTS metric_live_tag (
    metric_id BIGINT NOT NULL,
    tag_id BIGINT NOT NULL,
    PRIMARY KEY (metric_id,tag_id),
    FOREIGN KEY (metric_id) REFERENCES metric_current(metric_id),
    FOREIGN KEY (tag_id) REFERENCES tag_definition(tag_id)
);
ALTER TABLE metric_version MODIFY COLUMN dataset_id BIGINT NULL;
ALTER TABLE metric_version MODIFY COLUMN dataset_revision BIGINT NULL;

CREATE TABLE IF NOT EXISTS metric_graph_lock (id INT PRIMARY KEY);
MERGE INTO metric_graph_lock(id) KEY(id) VALUES (1);

CREATE TABLE IF NOT EXISTS metric_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    metric_id BIGINT NOT NULL,
    version_no INT NOT NULL,
    action_name VARCHAR(24) NOT NULL,
    actor VARCHAR(128) NOT NULL,
    details LONGTEXT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    FOREIGN KEY (metric_id) REFERENCES metric_definition(id)
);

ALTER TABLE metric_definition MODIFY COLUMN code VARCHAR(64) NULL;
ALTER TABLE metric_definition MODIFY COLUMN name VARCHAR(128) NULL;
ALTER TABLE metric_definition ADD COLUMN IF NOT EXISTS deleted_at DATETIME(6) NULL;
