package com.dorisjobs;

import java.security.Principal;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.dorisjobs.TableDdl.Change;

class TableControllerTest {
    private static final String TARGET = "ads.output";
    private static final Principal USER = () -> "dev";
    private final JdbcDorisGateway doris = mock(JdbcDorisGateway.class);
    private final JdbcTemplate db = new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1"));
    private final TableChangeTracker tracker = new TableChangeTracker(doris,db,new SqlPolicy());
    private final TableController controller = new TableController(doris,db,new SqlPolicy(),tracker);
    private String snapshot;

    @BeforeEach void setup() {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V3__table_changes.sql"),
                new ClassPathResource("db/migration/V4__table_change_progress.sql")).execute(db.getDataSource());
        db.execute("CREATE TABLE target_binding(job_id INT,target_id INT,db_name VARCHAR,table_name VARCHAR)");
        db.execute("CREATE TABLE job_definition(job_id INT,job_name VARCHAR)");
        db.execute("CREATE TABLE target_activation(target_id INT)");
        db.execute("CREATE TABLE metric_dataset(id INT,name VARCHAR,code VARCHAR,source_db VARCHAR,source_table VARCHAR,deleted_at TIMESTAMP)");
        db.execute("CREATE TABLE metric_dataset_usage(dataset_id INT,metric_name VARCHAR,version_label VARCHAR)");
        when(doris.databases()).thenReturn(List.of("ads"));
        when(doris.rows(startsWith("SELECT ENGINE"),eq(true))).thenReturn(List.of(Map.of("ENGINE","Doris")));
        when(doris.rows(startsWith("SHOW CREATE"),eq(true))).thenReturn(List.of(Map.of("Create Table","CREATE TABLE output (dt DATE) ENGINE=OLAP")));
        snapshot = (String)controller.detail(TARGET).get("snapshot");
    }

    private Change confirmed(String action,String clause) {
        var plan = controller.preview(new Change(TARGET,action,clause,snapshot,null),USER);
        return new Change(TARGET,action,clause,snapshot,plan.token());
    }

    @Test void refusesChangedOrReplayedStatements() {
        var change = confirmed("ALTER","ADD COLUMN papers BIGINT NULL");
        var altered = new Change(TARGET,"DROP","",snapshot,change.token());
        assertThatThrownBy(()->controller.execute(altered,USER)).hasMessageContaining("重新预览");
        controller.execute(change,USER);
        assertThatThrownBy(()->controller.execute(change,USER)).hasMessageContaining("已经提交");
        verify(doris,times(1)).write(anyString());
        assertThat(controller.history(TARGET)).hasSize(1);
    }

    @Test void rechecksBindingsAndStructure() {
        var drop = confirmed("DROP","");
        db.update("INSERT INTO metric_dataset VALUES(1,'科研','RES','ads','output',NULL)");
        assertThatThrownBy(()->controller.execute(drop,USER)).hasMessageContaining("关联");
        db.update("DELETE FROM metric_dataset");
        db.update("INSERT INTO target_binding VALUES(1,1,'ads','output')");
        db.update("INSERT INTO job_definition VALUES(1,'summary')");
        db.update("INSERT INTO target_activation VALUES(1)");
        assertThatThrownBy(()->controller.execute(drop,USER)).hasMessageContaining("关联");
        when(doris.rows(startsWith("SHOW CREATE"),eq(true))).thenReturn(List.of(Map.of("Create Table","CREATE TABLE output (dt DATE, x INT) ENGINE=OLAP")));
        assertThatThrownBy(()->controller.execute(drop,USER)).hasMessageContaining("结构已变更");
        verify(doris,never()).write(anyString());
    }

    @Test void restrictsCustomDdl() {
        for (String clause : List.of("DROP COLUMN a; DROP TABLE ads.other","RENAME other","SET (\"secret\"=\"value\")",
                "ADD PARTITION p VALUES [('2026-04-31'), ('2026-05-02'))","ADD COLUMN a INT -- comment")) {
            assertThatThrownBy(()->confirmed("ALTER",clause)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void batchChecksEveryClauseAndResolvesPositionsBeforeTypeChanges() {
        var clauses = List.of("MODIFY COLUMN papers BIGINT NULL","DROP COLUMN obsolete",
                "ADD COLUMN citations INT NULL AFTER papers");
        var input = new Change(TARGET,"COLUMNS","",snapshot,null,clauses);
        var plan = controller.preview(input, USER);
        assertThat(plan.sql()).containsSubsequence("ADD COLUMN citations","MODIFY COLUMN papers","DROP COLUMN obsolete");
        db.update("INSERT INTO metric_dataset VALUES(1,'科研','RES','ads','output',NULL)");
        var confirmed = new Change(TARGET,"COLUMNS","",snapshot,plan.token(),clauses);
        assertThatThrownBy(()->controller.execute(confirmed,USER)).hasMessageContaining("关联");
        assertThatThrownBy(()->controller.preview(new Change(TARGET,"COLUMNS","",snapshot,null,
                List.of("ADD COLUMN a INT","DROP COLUMN b; DROP TABLE ads.other")),USER))
                .isInstanceOf(IllegalArgumentException.class);
        verify(doris,never()).write(anyString());
    }

    private void job(String id, String state) {
        when(doris.rows(startsWith("SHOW ALTER"),eq(false))).thenReturn(
                List.of(Map.of("JobId",id,"State",state,"Progress","1/2","Msg","")));
    }

    @Test void waitsForNewJobThenTracksOnlyItsId() {
        job("41","FINISHED");
        controller.execute(confirmed("ALTER","ADD COLUMN papers INT"),USER);
        tracker.reconcile();
        assertThat(db.queryForObject("SELECT state FROM table_change",String.class)).isEqualTo("RUNNING");
        job("42","RUNNING");
        tracker.reconcile();
        assertThat(db.queryForObject("SELECT doris_job_id FROM table_change",Long.class)).isEqualTo(42);
        job("43","FINISHED");
        tracker.reconcile();
        assertThat(db.queryForObject("SELECT state FROM table_change",String.class)).isEqualTo("RUNNING");
        job("42","CANCELLED");
        tracker.reconcile();
        assertThat(db.queryForObject("SELECT state FROM table_change",String.class)).isEqualTo("FAILED");
        verify(doris,times(1)).write(anyString());
    }

    @Test void ambiguousJobsAreNeverMarkedSuccessful() {
        controller.execute(confirmed("ALTER","ADD COLUMN papers INT"),USER);
        when(doris.rows(startsWith("SHOW ALTER"),eq(false))).thenReturn(List.of(
                Map.of("JobId","12","State","FINISHED"),Map.of("JobId","13","State","FINISHED")));
        tracker.reconcile();
        assertThat(db.queryForObject("SELECT state FROM table_change",String.class)).isEqualTo("CHECK_REQUIRED");
    }
}
