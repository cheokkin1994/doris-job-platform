package com.dorisjobs.config;

import java.sql.*;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** One-time adoption of a populated, pre-Flyway platform database. */
@Component
@Profile("prod")
public class MasterSchemaAdoption implements FlywayMigrationStrategy {
    @Override
    public void migrate(Flyway flyway) {
        boolean adopt;
        try (Connection connection = flyway.getConfiguration().getDataSource().getConnection()) {
            adopt = needsBaseline(connection, flyway.getConfiguration().getTable());
        } catch (SQLException ex) {
            throw new IllegalStateException("无法核对旧版平台表，请确认连接和权限", ex);
        }
        if (adopt) flyway.baseline();
        flyway.migrate();
    }

    static boolean needsBaseline(Connection c, String historyTable) throws SQLException {
        var meta = c.getMetaData();
        var tables = new HashSet<String>();
        try (var rs = meta.getTables(c.getCatalog(), c.getSchema(), "%", null)) {
            while (rs.next()) tables.add(rs.getString("TABLE_NAME"));
        }
        if (tables.isEmpty()) return false;
        if (tables.contains(historyTable)) {
            if (!tables.containsAll(LEGACY.keySet()))
                throw new IllegalStateException("发现 Flyway 历史但平台表不完整，请核对数据库和迁移记录");
            return false;
        }
        // Never mark an empty, partial or unrelated database as V1.
        if (!tables.equals(LEGACY.keySet())) {
            var missing = new TreeSet<>(LEGACY.keySet());
            missing.removeAll(tables);
            tables.removeAll(LEGACY.keySet());
            throw new IllegalStateException("旧库与 master 表清单不符，未登记基线。缺少 " + missing + "，额外 " + tables);
        }
        try (Statement statement = c.createStatement()) {
            for (var table : LEGACY.entrySet()) {
                // Only fixed identifiers from the V1 contract below enter this query.
                try (var ignored = statement.executeQuery("SELECT " + table.getValue()
                        + " FROM " + table.getKey() + " WHERE 1=0")) {
                    // Selecting zero rows verifies column availability without reading business data.
                }
            }
        }
        for (var entry : UNIQUE.entrySet()) {
            var indexes = new HashMap<String, SortedMap<Integer, String>>();
            try (var rs = meta.getIndexInfo(c.getCatalog(), c.getSchema(), entry.getKey(), true, false)) {
                while (rs.next()) {
                    String name = rs.getString("INDEX_NAME"), column = rs.getString("COLUMN_NAME");
                    if (name != null && column != null)
                        indexes.computeIfAbsent(name, k -> new TreeMap<>()).put(rs.getInt("ORDINAL_POSITION"), column);
                }
            }
            if (indexes.values().stream().noneMatch(cols -> String.join(",", cols.values()).equals(entry.getValue())))
                throw new IllegalStateException("旧库缺少关键唯一约束 " + entry.getKey() + "(" + entry.getValue() + ")");
        }
        return true;
    }

    static final Map<String, String> UNIQUE = Map.of(
        "job_version", "job_id,version_no",
        "operation_request", "cluster_id,actor_id,idempotency_key",
        "daily_overview_snapshot", "business_date",
        "tag_definition", "tag_name",
        "backfill_attempt", "request_id,unit_key,attempt_no"
    );

    static final Map<String, String> LEGACY = Map.ofEntries(
        Map.entry("job_definition", "job_id,job_name,owner_id,description,created_at,updated_at"),
        Map.entry("job_version", "version_id,job_id,version_no,compute_sql,definition_mode,native_job_sql,schedule_config,execution_timezone,business_date_column,content_hash,validation_status,validation_result,created_by,created_at,published_at,tags_snapshot,publish_note"),
        Map.entry("target_binding", "target_id,job_id,cluster_id,catalog_name,db_name,table_name,environment,doris_table_id,created_at,updated_at"),
        Map.entry("doris_job_binding", "binding_id,target_id,job_id,version_id,cluster_id,doris_job_id,doris_job_name,staging_table,doris_created_at,created_at,retired_at"),
        Map.entry("target_activation", "target_id,binding_id,activated_at"),
        Map.entry("operation_request", "request_id,cluster_id,actor_id,idempotency_key,payload_hash,operation_type,target_id,target_table,doris_job_id,request_payload,platform_job_id,status,error_message,created_at,updated_at,finished_at"),
        Map.entry("operation_step", "step_id,request_id,step_code,attempt_no,sql_snapshot,doris_label,evidence,status,error_message,created_at,submitted_at,finished_at"),
        Map.entry("backfill_request", "request_id,source_version_id,template_sql,sql_diff,template_mode,execution_mode,start_date,end_date_exclusive,preview_hash"),
        Map.entry("backfill_attempt", "attempt_id,request_id,unit_key,attempt_no,cluster_id,db_name,label,sql_snapshot,evidence,status,error_message,created_at,submitted_at,finished_at"),
        Map.entry("backfill_partition", "request_id,biz_date,partition_name,current_attempt_id"),
        Map.entry("doris_task_snapshot", "cluster_id,doris_job_id,doris_task_id,doris_job_name,target_table,native_status,doris_label,native_created_at,native_finished_at,error_message,native_fields,synced_at"),
        Map.entry("job_action_guard", "cluster_id,doris_job_id,request_id,worker_id,lease_expires_at,lease_version,updated_at"),
        Map.entry("target_write_guard", "target_id,request_id,worker_id,lease_expires_at,lease_version,updated_at"),
        Map.entry("tag_definition", "tag_id,tag_name,enabled,created_at,updated_at"),
        Map.entry("job_tag", "job_id,tag_id"),
        Map.entry("daily_overview_snapshot", "snapshot_id,business_date,captured_at,snapshot_json"),
        Map.entry("job_runtime_state", "native_id,status,checked_at"),
        Map.entry("overview_job_detail", "snapshot_id,ordinal_no,job_id,name,target,status,has_data,row_json")
    );
}
