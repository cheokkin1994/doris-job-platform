package com.dorisjobs;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.sql.SqlPolicy;

import static com.dorisjobs.model.Models.*;
import static com.dorisjobs.sql.SqlPolicy.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="platform.mode",havingValue="demo",matchIfMissing=true)
public class DemoDorisGateway implements DorisGateway, DatasetSource.Reader {
    @Override public Connection openDatasetReader() throws SQLException { return DriverManager.getConnection(url); }
    private final Map<String,TableInfo> createdTables=new ConcurrentHashMap<>();
    private final Map<String,NativeJob> jobs=new ConcurrentHashMap<>();
    private final Map<String,Statement> queries=new ConcurrentHashMap<>();
    private final Map<String,WriteResult> writes=new ConcurrentHashMap<>();
    private final AtomicLong ids=new AtomicLong(System.currentTimeMillis());
    private final PlatformConfig config;
    private final String url="jdbc:h2:mem:demo_doris_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1";
    /** 注入所需依赖，初始化本组件使用的执行资源和配置。 */
    public DemoDorisGateway(PlatformConfig config,PlatformStore store){
        this.config=config;
        try(Connection c=DriverManager.getConnection(url);Statement s=c.createStatement()){
            s.execute("CREATE SCHEMA ods");s.execute("CREATE SCHEMA dws");s.execute("CREATE SCHEMA dws_test");
            s.execute("CREATE SCHEMA ads");
            s.execute("CREATE TABLE ads.research_output(dt DATE,faculty VARCHAR(100),papers BIGINT)");
            s.execute("COMMENT ON COLUMN ads.research_output.papers IS '论文数量'");
            s.execute("INSERT INTO ads.research_output VALUES (DATE '2026-06-29','商学院',12),"
                    + "(DATE '2026-06-30','商学院',13),(DATE '2026-06-30','医学院',21)");
            s.execute("CREATE TABLE ods.business_events(biz_date DATE,business_code VARCHAR(40),amount DECIMAL(28,2))");
            s.execute("CREATE TABLE dws.daily_summary(biz_date DATE,business_code VARCHAR(40),event_count BIGINT,amount DECIMAL(28,2))");
            s.execute("CREATE TABLE dws_test.daily_summary AS SELECT * FROM dws.daily_summary WHERE 1=0");
            LocalDate today=LocalDate.now(ZoneId.of("Asia/Shanghai"));
            try(PreparedStatement insert=c.prepareStatement("INSERT INTO ods.business_events VALUES(?,?,?)")){
                for(int day=1;day<=370;day++)for(int n=0;n<4;n++){insert.setObject(1,today.minusDays(day));insert.setString(2,n%2==0?"orders":"payments");insert.setBigDecimal(3,java.math.BigDecimal.valueOf(100+n*25));insert.addBatch();}insert.executeBatch();
            }
        }catch(SQLException e){throw new IllegalStateException(e);}
        for(Job j:store.jobs())if(j.nativeId()!=null&&!"DELETED".equals(j.status()))jobs.put(j.nativeId(),new NativeJob(j.nativeId(),j.nativeName(),j.status(),j.versions().stream().filter(v->v.number()==j.version()).findFirst().map(Version::ddl).orElse("")));
    }
    /** 批量验收专用：仅在本地演示库准备源数据和 150 张独立结果表。 */
    void prepareAcceptanceTables(){
        try(Connection c=DriverManager.getConnection(url);Statement s=c.createStatement()){
            LocalDate today=LocalDate.now(ZoneId.of("Asia/Shanghai"));
            for(int n=0;n<4;n++)s.executeUpdate("INSERT INTO ods.business_events VALUES (DATE '"+today+"','"+(n%2==0?"orders":"payments")+"',"+(100+n*25)+")");
            for(int i=1;i<=150;i++){
                String target="dws.acceptance_"+String.format("%03d",i);
                s.execute("CREATE TABLE "+target+" AS SELECT * FROM dws.daily_summary WHERE 1=0");
                s.executeUpdate("INSERT INTO "+target+" SELECT biz_date,business_code,COUNT(*),SUM(amount) FROM ods.business_events WHERE biz_date=DATE '"+today.minusDays(1)+"' GROUP BY biz_date,business_code");
                s.executeUpdate("INSERT INTO "+target+" VALUES (DATE '"+today+"','stale_demo',1,-1)");
                createdTables.put(target,new TableInfo(target,List.of("biz_date","business_code","event_count","amount")));
            }
        }catch(SQLException e){throw new IllegalStateException("无法准备本地批量验收表",e);}
    }
    /** 把演示使用的 Doris 日期表达式转换为 H2 可执行语法。 */
    private String demoSql(String sql){return sql.replaceAll("(?i)DATE_SUB\\s*\\(\\s*CURRENT_DATE\\s*\\(\\s*\\)\\s*,\\s*INTERVAL\\s+(\\d+)\\s+DAY\\s*\\)","DATEADD('DAY', -$1, CURRENT_DATE)");}
    /** 返回演示库表及动态创建的测试表字段。 */
    @Override public List<TableInfo> tables(){var result=new ArrayList<>(List.of(new TableInfo("dws.daily_summary",List.of("biz_date","business_code","event_count","amount")),new TableInfo("dws_test.daily_summary",List.of("biz_date","business_code","event_count","amount"))));result.addAll(createdTables.values());return result;}
    /** 检查演示目标表和日期字段，并通过 H2 执行计划检查计算 SQL。 */
    @Override public void validate(Draft d){require(tables().stream().anyMatch(t->t.name().equals(d.target())&&t.columns().contains(d.dateColumn())),"演示库中不存在目标表或日期字段");
        try(Connection c=DriverManager.getConnection(url);Statement s=c.createStatement()){s.executeQuery("EXPLAIN "+demoSql(d.computeSql())).close();}catch(SQLException e){throw new JdbcDorisGateway.RemoteError(e);}}
    /** 在本地 H2 执行只读演示查询并限制返回行数。 */
    @Override public QueryResult query(String id,String sql){long start=System.nanoTime();
        try(Connection c=DriverManager.getConnection(url);Statement s=c.createStatement()){
            s.setQueryTimeout(config.queryTimeoutSeconds());s.setMaxRows(config.queryMaxRows()+1);queries.put(id,s);
            if(Thread.currentThread().isInterrupted())throw new IllegalStateException("查询已取消");
            try(ResultSet rs=s.executeQuery(demoSql(sql))){List<String> cols=new ArrayList<>();List<List<Object>> rows=new ArrayList<>();for(int i=1;i<=rs.getMetaData().getColumnCount();i++)cols.add(rs.getMetaData().getColumnLabel(i).toLowerCase());while(rs.next()){List<Object> values=new ArrayList<>();for(int i=1;i<=cols.size();i++)values.add(rs.getString(i));rows.add(values);}boolean truncated=rows.size()>config.queryMaxRows();if(truncated)rows.removeLast();return new QueryResult(cols,rows,(System.nanoTime()-start)/1000000,truncated,Instant.now().toString(),true);}
        }catch(SQLException e){throw new JdbcDorisGateway.RemoteError(e);}finally{queries.remove(id);}
    }
    /** 尝试取消本地 H2 查询，不操作真实 Doris。 */
    @Override public void cancel(String id){Statement s=queries.get(id);if(s!=null)try{s.cancel();}catch(SQLException ignored){}}
    /** 读取内存中登记的模拟 Job。 */
    @Override public List<NativeJob> jobs(){return List.copyOf(jobs.values());}
    /** 把模拟 Job 保存到内存，不在 Doris 建立真实调度。 */
    @Override public NativeJob create(String name,String sql,String target){require(jobs.values().stream().noneMatch(j->j.name().equals(name)),"Job 名称已存在");NativeJob j=new NativeJob(""+ids.incrementAndGet(),name,"RUNNING",sql);jobs.put(j.id(),j);return j;}
    /** 更新或删除内存中的模拟调度，拒绝不存在的 Job。 */
    @Override public void action(NativeJob job,String action){require(jobs.containsKey(job.id()),"Job 不存在");if("DROP".equals(action))jobs.remove(job.id());else jobs.put(job.id(),new NativeJob(job.id(),job.name(),"PAUSE".equals(action)?"PAUSED":"RUNNING",job.sql()));}
    /** 返回演示模式的原生 Task 列表；此实现不生成真实 Doris Task。 */
    @Override public List<Map<String,Object>> tasks(String id){return List.of();}
    /** 生成演示日分区名称，限制为今天及历史业务日。 */
    @Override public String partition(String target,String dateColumn,LocalDate day){require(!day.isAfter(LocalDate.now(ZoneId.of("Asia/Shanghai"))),"演示仅支持今天及历史业务日");return "p"+day.toString().replace("-","");}
    /** 通过演示库查询指定业务日是否存在数据。 */
    @Override public TableOutput tableOutput(String target,String dateColumn,LocalDate day){
        SqlPolicy policy=new SqlPolicy();
        QueryResult result=query("overview_"+UUID.randomUUID(),"SELECT 1 AS present FROM "+policy.table(target)+" WHERE "+policy.identifier(dateColumn)+" = CAST('"+day+"' AS DATE) LIMIT 1");
        String name="p"+day.toString().replace("-","");return new TableOutput(target,name,name,!result.rows().isEmpty(),null);
    }
    /** 仅在本地 H2 执行平台支持的演示建表或写入，不连接真实 Doris。 */
    @Override public void write(String sql){
        if(sql.startsWith("CREATE DATABASE IF NOT EXISTS ")){
            try(Connection c=DriverManager.getConnection(url);Statement s=c.createStatement()){s.execute(sql.replace("CREATE DATABASE", "CREATE SCHEMA"));return;}
            catch(SQLException e){throw new JdbcDorisGateway.RemoteError(e);}
        }
        var clone=java.util.regex.Pattern.compile("(?is)^CREATE TABLE IF NOT EXISTS ([`\\w.]+) LIKE ([`\\w.]+);?$").matcher(sql);
        if(clone.matches()){
            String target=clone.group(1).replace("`",""),source=clone.group(2).replace("`","");
            var original=tables().stream().filter(t->t.name().equals(source)).findFirst().orElseThrow();
            try(Connection c=DriverManager.getConnection(url);Statement s=c.createStatement()){
                s.execute("CREATE TABLE IF NOT EXISTS "+clone.group(1)+" AS SELECT * FROM "+clone.group(2)+" WHERE 1=0");
                createdTables.putIfAbsent(target,new TableInfo(target,original.columns()));return;
            }catch(SQLException e){throw new JdbcDorisGateway.RemoteError(e);}
        }
        var manual=java.util.regex.Pattern.compile("(?is)^INSERT INTO ([`\\w.]+)\\s+WITH LABEL ([A-Za-z0-9_]+)\\s*(.+)$").matcher(sql.replaceFirst(";\\s*$",""));
        if(manual.matches()){
            try(Connection c=DriverManager.getConnection(url);Statement statement=c.createStatement()){
                statement.executeUpdate("INSERT INTO "+manual.group(1)+" "+demoSql(manual.group(3)));
                writes.put(manual.group(2),new WriteResult("SUCCEEDED",null,null,null));return;
            }catch(SQLException error){writes.put(manual.group(2),new WriteResult("FAILED",error.getMessage(),error.getErrorCode(),error.getSQLState()));throw new JdbcDorisGateway.RemoteError(error);}
        }
        // 演示按 SQL 中明确日期覆盖 H2 测试表；不会连接真实 Doris。
        var matcher=java.util.regex.Pattern.compile("(?is)^INSERT OVERWRITE TABLE ([`\\w.]+)\\s+PARTITION\\s*\\([^)]*\\)\\s+WITH LABEL [A-Za-z0-9_]+\\s+(.+)$").matcher(sql.replaceFirst(";\\s*$",""));
        require(matcher.matches(),"演示仅支持平台生成的日分区回填 SQL");
        var date=java.util.regex.Pattern.compile("'([0-9]{4}-[0-9]{2}-[0-9]{2})'").matcher(matcher.group(2));require(date.find(),"回填日期未提供");
        try(Connection c=DriverManager.getConnection(url)){c.setAutoCommit(false);try(PreparedStatement remove=c.prepareStatement("DELETE FROM "+matcher.group(1)+" WHERE biz_date=?");Statement insert=c.createStatement()){remove.setString(1,date.group(1));remove.executeUpdate();insert.executeUpdate("INSERT INTO "+matcher.group(1)+" "+demoSql(matcher.group(2)));c.commit();}catch(SQLException e){c.rollback();throw e;}}
        catch(SQLException e){throw new JdbcDorisGateway.RemoteError(e);}
    }
    /** 依次执行本地演示 SQL，逐条保存可查询的写入状态。 */
    @Override public List<WriteResult> writeBatch(List<String> statements){List<WriteResult> results=new ArrayList<>();for(String sql:statements){
        WriteResult result;try{write(sql);result=new WriteResult("SUCCEEDED",null,null,null);}catch(JdbcDorisGateway.RemoteError e){result=new WriteResult("FAILED",e.getMessage(),e.code,e.sqlState);}
        var label=java.util.regex.Pattern.compile("(?i)WITH LABEL ([A-Za-z0-9_]+)").matcher(sql);
        if(label.find())writes.put(label.group(1),result);results.add(result);
    }return results;}
    /** 读取内存中的演示写入结果，不存在时保持待核对状态。 */
    @Override public WriteResult writeStatus(String target,String label){return writes.getOrDefault(label,new WriteResult("RUNNING","演示执行记录不存在；未重新提交 SQL",null,null));}
}
