CREATE TABLE table_change (
  change_id CHAR(36) PRIMARY KEY,
  target_name VARCHAR(385) NOT NULL,
  actor VARCHAR(256) NOT NULL,
  ddl_sql TEXT NOT NULL,
  before_ddl LONGTEXT NOT NULL,
  state VARCHAR(32) NOT NULL,
  detail TEXT,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  KEY ix_table_change_target (target_name,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
