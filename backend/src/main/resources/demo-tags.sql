ALTER TABLE tag_definition ADD COLUMN IF NOT EXISTS tag_scope VARCHAR(12) NOT NULL DEFAULT 'COMMON';

CREATE TABLE IF NOT EXISTS metric_tag (
    metric_id BIGINT NOT NULL,
    tag_id BIGINT NOT NULL,
    PRIMARY KEY (metric_id, tag_id),
    FOREIGN KEY (metric_id) REFERENCES metric_definition(id) ON DELETE CASCADE,
    FOREIGN KEY (tag_id) REFERENCES tag_definition(tag_id)
);
