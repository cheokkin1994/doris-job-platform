package com.dorisjobs;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.model.Models;
import com.dorisjobs.sql.SqlPolicy;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import javax.sql.rowset.*;
import org.junit.jupiter.api.*;

class JdbcWriteStatusTest {
    Driver driver;
    Connection connection;
    Statement statement;
    JdbcDorisGateway gateway;
    String url;

    @BeforeEach void setup()throws Exception{
        url="jdbc:doris_status_test:"+UUID.randomUUID();
        driver=mock(Driver.class);connection=mock(Connection.class);statement=mock(Statement.class);
        when(driver.connect(eq(url),any(Properties.class))).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        DriverManager.registerDriver(driver);
        when(statement.executeQuery("SHOW VARIABLES LIKE 'system_time_zone'"))
            .thenAnswer(i->tableRows(new String[]{"Variable_name","Value"},List.of(List.of("system_time_zone","Asia/Shanghai"))));
        var doris=new PlatformConfig.Doris(url,"dws","writer","write-password","reader","read-password","_test");
        gateway=new JdbcDorisGateway(new PlatformConfig("prod",30,1000,366,doris,new PlatformConfig.Auth("developer","test-password")),new SqlPolicy());
    }
    @AfterEach void cleanup()throws Exception{DriverManager.deregisterDriver(driver);}
    @Test void createSelectsTargetDatabaseOnTheSameSessionWhenDorisHasNone()throws Exception{
        String ddl="CREATE JOB example ON SCHEDULE EVERY 1 DAY DO INSERT INTO `reporting`.`daily_summary` SELECT 1";
        ResultSet currentDatabase=mock(ResultSet.class);
        when(currentDatabase.next()).thenReturn(true);
        when(currentDatabase.getString(1)).thenReturn("");
        when(statement.executeQuery("SELECT DATABASE()")).thenReturn(currentDatabase);
        when(statement.executeQuery("SELECT * FROM JOBS(\"type\"=\"insert\")"))
            .thenReturn(tableRows(new String[]{"Id","Name","Status"},List.of(List.of("12","example","RUNNING"))));

        assertThat(gateway.create("example",ddl,"reporting.daily_summary").id()).isEqualTo("12");
        var order=inOrder(connection,statement);
        order.verify(statement).executeQuery("SELECT DATABASE()");
        order.verify(statement).execute("USE `reporting`");
        order.verify(statement).execute(ddl);
        order.verify(connection).close();
        order.verify(statement).executeQuery("SELECT * FROM JOBS(\"type\"=\"insert\")");
        verify(driver,times(2)).connect(eq(url),argThat(p->"writer".equals(p.getProperty("user"))));
    }
    @Test void createPreservesTheDatabaseSelectedByTheJdbcConnection()throws Exception{
        String ddl="CREATE JOB example ON SCHEDULE EVERY 1 DAY DO INSERT INTO `dws`.`daily_summary` SELECT 1";
        when(statement.executeQuery("SELECT DATABASE()"))
            .thenReturn(tableRows(new String[]{"DATABASE()"},List.of(List.of("analytics"))));
        when(statement.executeQuery("SELECT * FROM JOBS(\"type\"=\"insert\")"))
            .thenReturn(tableRows(new String[]{"Id","Name","Status"},List.of(List.of("12","example","RUNNING"))));

        assertThat(gateway.create("example",ddl,"dws.daily_summary").id()).isEqualTo("12");
        verify(statement,never()).execute(startsWith("USE "));
    }
    @Test void databaseBrowserUsesReadAccountAndIncludesDatabasesWithoutTables() throws Exception {
        CachedRowSet rows=RowSetProvider.newFactory().createCachedRowSet();
        RowSetMetaDataImpl meta=new RowSetMetaDataImpl();meta.setColumnCount(1);
        meta.setColumnName(1,"Database");meta.setColumnLabel(1,"Database");meta.setColumnType(1,Types.VARCHAR);
        rows.setMetaData(meta);
        for(String name:List.of("information_schema","mysql","__internal_schema","dws","empty_database")){
            rows.moveToInsertRow();rows.updateString(1,name);rows.insertRow();rows.moveToCurrentRow();
        }
        rows.beforeFirst();when(statement.executeQuery("SHOW DATABASES")).thenReturn(rows);
        assertThat(gateway.databases()).containsExactly("dws","empty_database");
        verify(driver).connect(eq(url),argThat(p->"reader".equals(p.getProperty("user"))));
        verify(driver,never()).connect(eq(url),argThat(p->"writer".equals(p.getProperty("user"))));
    }
    CachedRowSet load(String state,String error)throws Exception{
        CachedRowSet rows=RowSetProvider.newFactory().createCachedRowSet();
        RowSetMetaDataImpl meta=new RowSetMetaDataImpl();meta.setColumnCount(2);
        meta.setColumnName(1,"State");meta.setColumnLabel(1,"State");meta.setColumnType(1,Types.VARCHAR);
        meta.setColumnName(2,"ErrorMsg");meta.setColumnLabel(2,"ErrorMsg");meta.setColumnType(2,Types.VARCHAR);
        rows.setMetaData(meta);
        if(state!=null){rows.moveToInsertRow();rows.updateString(1,state);rows.updateString(2,error);rows.insertRow();rows.moveToCurrentRow();rows.beforeFirst();}
        return rows;
    }
    @Test void mapsRemoteTerminalAndRunningStatesAndUsesExactLabel()throws Exception{
        for(var entry:Map.of("FINISHED","SUCCEEDED","CANCELLED","FAILED","PENDING","RUNNING","LOADING","RUNNING","ETL","RUNNING").entrySet()){
            when(statement.executeQuery(anyString())).thenReturn(load(entry.getKey(),"remote error"));
            var result=gateway.writeStatus("dws.daily_summary","bf_test_20261125");
            assertThat(result.status()).isEqualTo(entry.getValue());
            if(entry.getKey().equals("CANCELLED"))assertThat(result.error()).isEqualTo("remote error");
        }
        verify(statement,times(5)).executeQuery("SHOW LOAD FROM `dws` WHERE LABEL = 'bf_test_20261125' ORDER BY CreateTime DESC LIMIT 1");
        verify(driver,times(5)).connect(eq(url),argThat(p->"writer".equals(p.getProperty("user"))));
    }
    @Test void missingOrUnavailableResultNeverBecomesFailure()throws Exception{
        when(statement.executeQuery(anyString())).thenReturn(load(null,null));
        assertThat(gateway.writeStatus("dws.daily_summary","bf_test").status()).isEqualTo("RUNNING");
        when(statement.executeQuery(anyString())).thenThrow(new SQLException("network unavailable","08000"));
        assertThatThrownBy(()->gateway.writeStatus("dws.daily_summary","bf_test")).isInstanceOf(JdbcDorisGateway.RemoteError.class);
        assertThatThrownBy(()->gateway.writeStatus("dws.daily_summary","x' OR 1=1")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void truncatedBatchResultsKeepUnreturnedDatesRunning()throws Exception{
        when(statement.executeBatch()).thenThrow(new BatchUpdateException("one failed","HY000",1105,new int[]{Statement.SUCCESS_NO_INFO,Statement.EXECUTE_FAILED}));
        var results=gateway.writeBatch(List.of("first","second","third"));
        assertThat(results.stream().map(DorisGateway.WriteResult::status)).containsExactly("SUCCEEDED","FAILED","RUNNING");
    }
    @Test void explicitFailureDoesNotRequireAnExceptionAndUnknownCountsStayRunning()throws Exception{
        when(statement.executeBatch()).thenReturn(new int[]{Statement.EXECUTE_FAILED,-4});
        assertThat(gateway.writeBatch(List.of("first","second")).stream().map(DorisGateway.WriteResult::status)).containsExactly("FAILED","RUNNING");
    }
    @Test void sqlQueriesAndVersionTrialsUseOnlyReadCredentials()throws Exception{
        when(statement.executeQuery("SELECT 1")).thenReturn(load("FINISHED",null),load("FINISHED",null));
        // Ordinary SQL and version-bound trials share this gateway entry point.
        gateway.query("ordinary-query","SELECT 1");
        gateway.query("version-trial","SELECT 1");
        verify(driver,times(2)).connect(eq(url),argThat(p->"reader".equals(p.getProperty("user"))&&"read-password".equals(p.getProperty("password"))));
        verify(driver,never()).connect(eq(url),argThat(p->"writer".equals(p.getProperty("user"))));
    }
    @Test void readConnectionFailureNeverFallsBackToManagementAccount()throws Exception{
        when(driver.connect(eq(url),argThat(p->"reader".equals(p.getProperty("user")))))
                .thenThrow(new SQLException("Read account authentication failed","28000"));
        assertThatThrownBy(()->gateway.query("failed-query","SELECT 1")).isInstanceOf(JdbcDorisGateway.RemoteError.class);
        verify(driver,never()).connect(eq(url),argThat(p->"writer".equals(p.getProperty("user"))));
    }
    @Test void missingReadAccountPreventsProdGatewayStartup(){
        var doris=new PlatformConfig.Doris(url,"dws","writer","write-password","","","_test");
        var config=new PlatformConfig("prod",30,1000,366,doris,new PlatformConfig.Auth("developer","test-password"));
        assertThatThrownBy(()->new JdbcDorisGateway(config,new SqlPolicy())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("DORIS_READ_USERNAME");
    }
    @Test void discoveryFiltersTaskDatesInDorisIncludingMonthBoundary()throws Exception{
        when(statement.executeQuery(startsWith("SELECT * FROM TASKS"))).thenReturn(load(null,null));
        assertThat(gateway.tasksForDay("123",LocalDate.of(2026,11,30))).isEmpty();
        verify(statement).executeQuery("SELECT * FROM TASKS(\"type\"=\"insert\") WHERE JobId = 123 AND CreateTime >= '2026-11-30 00:00:00' AND CreateTime < '2026-12-01 00:00:00' ORDER BY CreateTime DESC");
        assertThatThrownBy(()->gateway.tasksForDay("123 OR 1=1",LocalDate.of(2026,11,30))).isInstanceOf(IllegalArgumentException.class);
    }
    CachedRowSet tableRows(String[] columns,List<List<String>> values)throws Exception {
        CachedRowSet rows=RowSetProvider.newFactory().createCachedRowSet();RowSetMetaDataImpl meta=new RowSetMetaDataImpl();meta.setColumnCount(columns.length);
        for(int i=0;i<columns.length;i++){meta.setColumnName(i+1,columns[i]);meta.setColumnLabel(i+1,columns[i]);meta.setColumnType(i+1,Types.VARCHAR);}rows.setMetaData(meta);
        for(var value:values){rows.moveToInsertRow();for(int i=0;i<columns.length;i++)rows.updateString(i+1,value.get(i));rows.insertRow();rows.moveToCurrentRow();}rows.beforeFirst();return rows;
    }
    void partitionMetadata(String ddl,List<List<String>> partitions)throws Exception {
        when(statement.executeQuery("SHOW PARTITIONS FROM `dws`.`minute_orders`"))
            .thenAnswer(i->tableRows(new String[]{"PartitionName","PartitionKey","Range"},partitions));
        when(statement.executeQuery("SHOW CREATE TABLE `dws`.`minute_orders`"))
            .thenAnswer(i->tableRows(new String[]{"Table","Create Table"},List.of(List.of("minute_orders",ddl))));
        when(statement.executeQuery("DESC `dws`.`minute_orders`"))
            .thenAnswer(i->tableRows(new String[]{"Field","Type"},List.of(List.of("dt","DATE"))));
    }
    static final String DAY_DDL="CREATE TABLE minute_orders(dt DATE) AUTO PARTITION BY RANGE (date_trunc(`dt`, 'day')) ()";
    @Test void missingDayPlansCreationWithoutExecutingDdlAndCreatesOnlyOnEnsure()throws Exception {
        List<List<String>> partitions=new ArrayList<>();partitionMetadata(DAY_DDL,partitions);
        LocalDate day=LocalDate.of(2026,11,1);var plan=gateway.planPartition("dws.minute_orders","dt",day);
        assertThat(plan.name()).isEqualTo("p20261101000000");assertThat(plan.createSql()).contains("ADD PARTITION IF NOT EXISTS", "VALUES [('2026-11-01'), ('2026-11-02'))");
        verify(statement,never()).execute(startsWith("ALTER TABLE"));
        when(statement.execute(plan.createSql())).thenAnswer(i->{partitions.add(List.of(plan.name(),"dt","[types: [DATEV2]; keys: [2026-11-01]; ..types: [DATEV2]; keys: [2026-11-02]; )"));return false;});
        assertThat(gateway.ensurePartition("dws.minute_orders","dt",day)).isEqualTo(plan.name());
        assertThat(gateway.planPartition("dws.minute_orders","dt",day).createSql()).isNull();
        verify(statement,times(1)).execute(plan.createSql());
    }
    @Test void refusesToOverwriteWholeMonthOrConfuseHourBoundariesWithDay()throws Exception {
        for(String range:List.of("[2026-11-01, 2026-12-01)","[2026-11-01 01:00:00, 2026-11-02 01:00:00)")){
            partitionMetadata(DAY_DDL,List.of(List.of("p_bad","dt",range)));
            assertThatThrownBy(()->gateway.planPartition("dws.minute_orders","dt",LocalDate.of(2026,11,1))).hasMessageContaining("非独立日分区");
        }
        verify(statement,never()).execute(startsWith("ALTER TABLE"));
    }
    @Test void emptyMinutePartitionedTableCannotBeSilentlyConvertedToDaily()throws Exception {
        partitionMetadata(DAY_DDL.replace("'day'","'minute'"),List.of());
        assertThatThrownBy(()->gateway.planPartition("dws.minute_orders","dt",LocalDate.of(2026,11,1))).hasMessageContaining("不支持月、小时、分钟");
        verify(statement,never()).execute(startsWith("ALTER TABLE"));
    }
    @Test void createAcknowledgementLossIsResolvedByCheckingActualBoundaries()throws Exception {
        List<List<String>> partitions=new ArrayList<>();partitionMetadata(DAY_DDL,partitions);LocalDate day=LocalDate.of(2026,11,1);
        String ddl=gateway.planPartition("dws.minute_orders","dt",day).createSql();
        when(statement.execute(ddl)).thenAnswer(i->{partitions.add(List.of("p20261101000000","dt","[2026-11-01, 2026-11-02)"));throw new SQLTimeoutException("ack lost","HYT00");});
        assertThat(gateway.ensurePartition("dws.minute_orders","dt",day)).isEqualTo("p20261101000000");
    }

    @Test void multiDayPreviewReadsMetadataOnceReusesConnectionsAndStillExplainsEveryDay()throws Exception{
        PreparedStatement columns=mock(PreparedStatement.class);
        when(connection.prepareStatement(startsWith("SELECT COLUMN_NAME FROM information_schema.columns"))).thenReturn(columns);
        when(columns.executeQuery()).thenAnswer(i->tableRows(new String[]{"COLUMN_NAME"},List.of(List.of("dt"))));
        partitionMetadata(DAY_DDL,List.of());
        when(statement.executeQuery(startsWith("EXPLAIN "))).thenAnswer(i->tableRows(new String[]{"plan"},List.of(List.of("ok"))));
        try(var preview=gateway.openBackfillValidation()){
            assertThat(preview.tableExists("dws.minute_orders")).isTrue();
            for(int n=0;n<30;n++){
                LocalDate day=LocalDate.of(2026,11,1).plusDays(n);
                preview.validate(new Models.Draft("1",1,"demo","dws.minute_orders","dt","TEMPLATE","SELECT CAST('"+day+"' AS DATE) AS dt","",null,List.of(),"",null));
                assertThat(preview.planPartition("dws.minute_orders","dt",day).createSql()).contains(day.toString());
            }
        }
        verify(columns,times(1)).executeQuery();verify(columns).setString(1,"dws");verify(columns).setString(2,"minute_orders");
        verify(statement,times(30)).executeQuery(startsWith("EXPLAIN SELECT"));
        verify(statement,times(30)).executeQuery(startsWith("EXPLAIN INSERT"));
        verify(statement,times(1)).executeQuery("SHOW PARTITIONS FROM `dws`.`minute_orders`");
        verify(statement,times(1)).executeQuery("SHOW CREATE TABLE `dws`.`minute_orders`");
        verify(statement,times(1)).executeQuery("DESC `dws`.`minute_orders`");
        verify(statement,never()).executeQuery("SHOW DATABASES");verify(statement,never()).execute(startsWith("ALTER TABLE"));
        verify(driver,times(1)).connect(eq(url),argThat(p->"reader".equals(p.getProperty("user"))));
        verify(driver,times(1)).connect(eq(url),argThat(p->"writer".equals(p.getProperty("user"))));
        verify(connection,times(2)).close();
        // A later preview must reread metadata rather than retain stale process-wide state.
        partitionMetadata(DAY_DDL,List.of(List.of("p_new","dt","[2026-11-01, 2026-11-02)")));
        try(var preview=gateway.openBackfillValidation()){
            assertThat(preview.planPartition("dws.minute_orders","dt",LocalDate.of(2026,11,1)).name()).isEqualTo("p_new");
        }
        verify(statement,times(2)).executeQuery("SHOW PARTITIONS FROM `dws`.`minute_orders`");
    }

    @Test void previewRejectsInvalidLaterDayAndClosesReadAndWriteConnections()throws Exception{
        PreparedStatement columns=mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(columns);
        when(columns.executeQuery()).thenAnswer(i->tableRows(new String[]{"COLUMN_NAME"},List.of(List.of("dt"))));
        when(statement.executeQuery(startsWith("EXPLAIN "))).thenAnswer(i->tableRows(new String[]{"plan"},List.of(List.of("ok"))));
        when(statement.executeQuery("EXPLAIN SELECT invalid")).thenThrow(new SQLException("bad date expression","42000"));
        assertThatThrownBy(()->{
            try(var preview=gateway.openBackfillValidation()){
                preview.validate(new Models.Draft("1",1,"demo","dws.minute_orders","dt","TEMPLATE","SELECT 1","",null,List.of(),"",null));
                preview.validate(new Models.Draft("1",1,"demo","dws.minute_orders","dt","TEMPLATE","SELECT invalid","",null,List.of(),"",null));
            }
        }).isInstanceOf(JdbcDorisGateway.RemoteError.class).hasMessageContaining("bad date expression");
        verify(connection,times(2)).close();
    }

    @Test void utcFeTasksAreConvertedAndShanghaiDayFilterUsesUtcBoundaries()throws Exception {
        when(statement.executeQuery("SHOW VARIABLES LIKE 'system_time_zone'"))
            .thenAnswer(i->tableRows(new String[]{"Value"},List.of(List.of("UTC"))));
        when(statement.executeQuery(startsWith("SELECT * FROM TASKS")))
            .thenAnswer(i->tableRows(new String[]{"CreateTime","StartTime","FinishTime"},List.of(List.of("2026-11-30 16:00:05","2026-11-30 16:00:06",""))));
        var tasks=gateway.tasksForDay("123",LocalDate.of(2026,12,1));
        assertThat(tasks.getFirst().get("CreateTime")).isEqualTo("2026-11-30T16:00:05Z");
        assertThat(tasks.getFirst().get("sourceCreateTime")).isEqualTo("2026-11-30 16:00:05");
        assertThat(gateway.normalizeTaskTimes(tasks)).isEqualTo(tasks);
        verify(statement).executeQuery("SELECT * FROM TASKS(\"type\"=\"insert\") WHERE JobId = 123 AND CreateTime >= '2026-11-30 16:00:00' AND CreateTime < '2026-12-01 16:00:00' ORDER BY CreateTime DESC");
    }

    @Test void overviewCountsActualRowsInTodayPartitionRatherThanMetadataRowCount()throws Exception {
        LocalDate today=LocalDate.of(2026,11,27);partitionMetadata(DAY_DDL,List.of());
        when(statement.executeQuery("SHOW PARTITIONS FROM `dws`.`minute_orders`"))
            .thenAnswer(i->tableRows(new String[]{"PartitionName","PartitionKey","Range","RowCount"},List.of(List.of("p20261127000000","dt","[2026-11-27, 2026-11-28)","9999"))));
        String probe="SELECT 1 AS present FROM `dws`.`minute_orders` PARTITION (`p20261127000000`) LIMIT 1";
        when(statement.executeQuery(probe)).thenAnswer(i->tableRows(new String[]{"present"},List.of()));
        assertThat(gateway.tableOutput("dws.minute_orders","dt",today).hasTodayData()).isFalse();
        when(statement.executeQuery(probe)).thenAnswer(i->tableRows(new String[]{"present"},List.of(List.of("1"))));
        assertThat(gateway.tableOutput("dws.minute_orders","dt",today).hasTodayData()).isTrue();
        assertThat(gateway.tableOutput("dws.minute_orders","dt",today.minusDays(1)).hasTodayData()).isFalse();
        verify(driver,times(2)).connect(eq(url),argThat(p->"reader".equals(p.getProperty("user"))));
        verify(statement,never()).execute(startsWith("ALTER TABLE"));
    }

}
