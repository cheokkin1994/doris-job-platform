package com.dorisjobs.config;

import java.sql.*;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class MasterSchemaAdoptionTest {
    private final String url = "jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    private final Flyway flyway = Flyway.configure().dataSource(url,"sa","")
            .baselineVersion("1").baselineOnMigrate(false).cleanDisabled(true).load();
    private final MasterSchemaAdoption upgrade = new MasterSchemaAdoption();

    private void legacy(Statement s) throws SQLException {
        for (var table : MasterSchemaAdoption.LEGACY.entrySet()) {
            String columns = table.getKey().equals("tag_definition")
                    ? "tag_id BIGINT PRIMARY KEY,tag_name VARCHAR,enabled BOOLEAN,created_at TIMESTAMP,updated_at TIMESTAMP"
                    : table.getValue().replace(",", " VARCHAR,")+" VARCHAR";
            s.execute("CREATE TABLE "+table.getKey()+" ("+columns+")");
        }
        for(var constraint: MasterSchemaAdoption.UNIQUE.entrySet())
            s.execute("CREATE UNIQUE INDEX ux_"+constraint.getKey()+" ON "+constraint.getKey()+"("+constraint.getValue()+")");
    }

    @Test void baselineRetainsDataAndAppliesMigrationsOnlyOnce() throws Exception {
        try (var c=DriverManager.getConnection(url,"sa","");var s=c.createStatement()) {
            legacy(s);
            s.execute("INSERT INTO job_definition(job_name) VALUES ('preserved')");
            s.execute("INSERT INTO tag_definition(tag_id,tag_name) VALUES(1,'old')");
            assertThatThrownBy(flyway::migrate).hasMessageContaining("non-empty");
            upgrade.migrate(flyway);
            upgrade.migrate(flyway);
            assertThat(flyway.migrate().migrationsExecuted).isZero();
            for (String view : List.of("tables", "columns")) {
                try (var rs = s.executeQuery("SELECT COUNT(*) FROM information_schema." + view
                        + " WHERE table_schema='public' AND table_name <> 'flyway_schema_history'"
                        + " AND (remarks IS NULL OR remarks = '')")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getInt(1)).as(view).isZero();
                }
            }
            try(var rs=s.executeQuery("SELECT version,type,success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank")){
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("1");
                assertThat(rs.getString(2)).isEqualTo("BASELINE");
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("2");
                assertThat(rs.getString(2)).isEqualTo("SQL");
                assertThat(rs.getBoolean(3)).isTrue();
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("3");
                assertThat(rs.getBoolean(3)).isTrue();
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("4");
                assertThat(rs.getBoolean(3)).isTrue();
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("5");
                assertThat(rs.getBoolean(3)).isTrue();
                assertThat(rs.next()).isFalse();
            }
            try(var rs=s.executeQuery("SELECT tag_scope FROM tag_definition WHERE tag_id=1")){
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("COMMON");
            }
            try(var rs=s.executeQuery("SELECT job_name FROM job_definition")){
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo("preserved");
            }
            s.execute("SELECT revision FROM metric_domain");
            s.execute("SELECT deleted_at FROM metric_definition");
            s.execute("SELECT version_no FROM metric_release");
            try(var rs=s.executeQuery("SELECT COUNT(*) FROM metric_graph_lock WHERE id=1")){
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isOne();
            }
            for(String table:List.of("metric_version","metric_definition")){
                var fields=table.equals("metric_version")?List.of("dataset_id","dataset_revision"):List.of("code","name");
                for(String field:fields){
                    try(var rs=c.getMetaData().getColumns(null,null,table,field)){
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getInt("NULLABLE")).isEqualTo(DatabaseMetaData.columnNullable);
                    }
                }
            }
        }
    }

    @Test void distinguishesEmptyPartialOrIncompatibleDatabase() throws Exception {
        try (var c=DriverManager.getConnection(url,"sa","");var s=c.createStatement()) {
            assertThat(MasterSchemaAdoption.needsBaseline(c,"flyway_schema_history")).isFalse();
            s.execute("CREATE TABLE flyway_schema_history (id INT)");
            assertThatThrownBy(()->upgrade.migrate(flyway)).hasMessageContaining("平台表不完整");
            s.execute("DROP TABLE flyway_schema_history");
            legacy(s);
            s.execute("DROP INDEX ux_job_version");
            assertThatThrownBy(()->upgrade.migrate(flyway)).hasMessageContaining("唯一约束");
            s.execute("ALTER TABLE job_definition DROP COLUMN job_name");
            assertThatThrownBy(()->upgrade.migrate(flyway)).hasRootCauseInstanceOf(SQLException.class);
            s.execute("CREATE TABLE unrelated (id INT)");
            assertThatThrownBy(()->upgrade.migrate(flyway)).hasMessageContaining("unrelated");
            assertThatThrownBy(()->s.execute("SELECT * FROM flyway_schema_history")).isInstanceOf(SQLException.class);
        }
    }
}
