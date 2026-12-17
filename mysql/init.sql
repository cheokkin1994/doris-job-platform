-- 只用于创建空平台库。prod 启动时由 Flyway 建表，已有平台库无需执行本文件。
CREATE DATABASE IF NOT EXISTS doris_job_platform
    CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_as_cs;
