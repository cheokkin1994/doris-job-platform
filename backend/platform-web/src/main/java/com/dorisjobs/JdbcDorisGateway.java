package com.dorisjobs;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.sql.SqlPolicy;

import static com.dorisjobs.model.Models.*;
import static com.dorisjobs.sql.SqlPolicy.*;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="platform.mode", havingValue="prod")
public class JdbcDorisGateway implements DorisGateway, DatasetSource.Reader {
    @Override public Connection openDatasetReader() throws SQLException { return connect(true); }
    private final PlatformConfig config;
    private final SqlPolicy policy;
    private volatile ZoneId taskTimeZone;
    private final Map<String, Statement> running = new ConcurrentHashMap<>();
    /** 注入所需依赖，初始化本组件使用的执行资源和配置。 */
    public JdbcDorisGateway(PlatformConfig config, SqlPolicy policy) {
        this.config = config; this.policy = policy;
        require(!blank(config.doris().readUsername()), "prod 模式必须配置独立的 Doris 只读账号 DORIS_READ_USERNAME");
        require(!config.doris().url().toLowerCase().contains("allowmultiqueries=true"), "Doris JDBC 必须禁用多语句执行");
        require(config.queryMaxRows() > 0 && config.queryMaxRows() <= 10000 && config.queryTimeoutSeconds() > 0, "查询限制配置无效");
    }
    /** 按读写用途选择 Doris 账号，每个新会话设置为 UTC+8；初始化失败时关闭连接。 */
    private Connection connect(boolean read) throws SQLException {
        var c = config.doris();
        Connection connection = DriverManager.getConnection(c.url(), read ? c.readUsername() : c.username(), read ? c.readPassword() : c.password());
        try (Statement s = connection.createStatement()) { s.execute("SET time_zone = '+08:00'"); }
        catch (SQLException e) { connection.close(); throw e; }
        return connection;
    }
    /** 执行受超时和行数限制的查询，统一包装 Doris SQL 异常。 */
    public List<Map<String,Object>> rows(String sql, boolean read) {
        try (Connection c = connect(read); Statement s = c.createStatement()) {
            s.setQueryTimeout(config.queryTimeoutSeconds()); s.setMaxRows(10000);
            try (ResultSet rs = s.executeQuery(sql)) { return maps(rs); }
        } catch (SQLException e) { throw new RemoteError(e); }
    }
    public List<Map<String,Object>> metadata(String sql, List<?> params) {
        try (Connection c = connect(true); PreparedStatement s = c.prepareStatement(sql)) {
            s.setQueryTimeout(config.queryTimeoutSeconds());
            for (int i=0; i<params.size(); i++) s.setObject(i+1, params.get(i));
            try (ResultSet rs = s.executeQuery()) { return maps(rs); }
        } catch (SQLException e) { throw new RemoteError(e); }
    }

    /** 将 ResultSet 行转换为按返回列名索引的 Map 列表。 */
    private List<Map<String,Object>> maps(ResultSet rs) throws SQLException {
        List<Map<String,Object>> rows = new ArrayList<>();
        while (rs.next()) { Map<String,Object> r = new LinkedHashMap<>(); for (int i=1;i<=rs.getMetaData().getColumnCount();i++) r.put(rs.getMetaData().getColumnLabel(i), rs.getString(i)); rows.add(r); }
        return rows;
    }
    /** 忽略列名大小写读取 Doris 元数据，空值使用空字符串。 */
    public static String field(Map<String,Object> row, String name) { return DorisGateway.field(row, name); }
    /** 使用只读账号浏览可见业务库，过滤系统库。 */
    @Override public List<String> databases() {
        return rows("SHOW DATABASES",true).stream().map(row -> field(row,"Database"))
            .filter(db -> !blank(db) && !Set.of("information_schema","mysql","__internal_schema").contains(db.toLowerCase(Locale.ROOT)))
            .distinct().sorted().toList();
    }
    /** 使用只读账号读取可见表及字段，供目标表选择与结构验证。 */
    @Override public List<TableInfo> tables() {
        List<TableInfo> result = new ArrayList<>();
        for (String db : databases()) {
            try (Connection c=connect(true); PreparedStatement s=c.prepareStatement("SELECT TABLE_NAME,COLUMN_NAME FROM information_schema.columns WHERE TABLE_SCHEMA=? ORDER BY TABLE_NAME,ORDINAL_POSITION")) {
                s.setString(1,db); s.setQueryTimeout(config.queryTimeoutSeconds());
                Map<String,List<String>> grouped=new LinkedHashMap<>();
                try(ResultSet rs=s.executeQuery()){while(rs.next()) grouped.computeIfAbsent(rs.getString(1), k->new ArrayList<>()).add(rs.getString(2));}
                for(var e:grouped.entrySet())result.add(new TableInfo(db+"."+e.getKey(),e.getValue()));
            } catch(SQLException e){throw new RemoteError(e);}
        }
        return result;
    }
    /** 只执行执行计划检查，校验日期字段和计算 SQL 与目标结构的兼容性。 */
    @Override public void validate(Draft d) {
        TableInfo target=tables().stream().filter(t->t.name().equals(d.target())).findFirst().orElseThrow(()->new IllegalArgumentException("目标表不存在或只读账号无权访问"));
        require(target.columns().contains(d.dateColumn()), "目标表没有所选业务日期字段");
        rows("EXPLAIN "+d.computeSql(),true);
        // 仅取查询元数据，验证目标字段数量；完整 SQL 中的列清单由 Doris EXPLAIN INSERT 进一步核对。
        rows("EXPLAIN INSERT INTO "+policy.table(d.target())+insertColumns(d)+" "+d.computeSql(),false);
    }
    @Override public BackfillValidation openBackfillValidation(){return new PreviewValidation();}
    /** 请求内缓存，只读取选中的表；读写账号连接分开，结束后全部释放。 */
    private final class PreviewValidation implements BackfillValidation {
        private Connection readConnection,writeConnection;
        private final Map<String,List<String>> columns=new HashMap<>();
        private final Map<String,List<Map<String,Object>>> metadata=new HashMap<>();
        private Connection connection(boolean read)throws SQLException{
            if(read){if(readConnection==null)readConnection=connect(true);return readConnection;}
            if(writeConnection==null)writeConnection=connect(false);return writeConnection;
        }
        private List<Map<String,Object>> query(String sql,boolean read){
            try(Statement statement=connection(read).createStatement()){
                statement.setQueryTimeout(config.queryTimeoutSeconds());statement.setMaxRows(10000);
                try(ResultSet result=statement.executeQuery(sql)){return maps(result);}
            }catch(SQLException error){throw new RemoteError(error);}
        }
        private List<String> columns(String target){return columns.computeIfAbsent(target,key->{
            policy.table(key);String[] parts=key.split("\\.");
            try(PreparedStatement statement=connection(true).prepareStatement("SELECT COLUMN_NAME FROM information_schema.columns WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY ORDINAL_POSITION")){
                statement.setString(1,parts[0]);statement.setString(2,parts[1]);statement.setQueryTimeout(config.queryTimeoutSeconds());
                try(ResultSet result=statement.executeQuery()){List<String> names=new ArrayList<>();while(result.next())names.add(result.getString(1));return names;}
            }catch(SQLException error){throw new RemoteError(error);}
        });}
        private List<Map<String,Object>> metadata(String sql){return metadata.computeIfAbsent(sql,key->query(key,false));}
        public boolean tableExists(String target){return !columns(target).isEmpty();}
        public void validate(Draft definition){
            List<String> fields=columns(definition.target());require(!fields.isEmpty(),"目标表不存在或只读账号无权访问");
            require(fields.contains(definition.dateColumn()),"目标表没有所选业务日期字段");
            query("EXPLAIN "+definition.computeSql(),true);
            query("EXPLAIN INSERT INTO "+policy.table(definition.target())+insertColumns(definition)+" "+definition.computeSql(),false);
        }
        public PartitionPlan planPartition(String target,String dateColumn,LocalDate day){
            return partitionPlan(target,dateColumn,day,metadata("SHOW PARTITIONS FROM "+policy.table(target)),this::metadata);
        }
        public void close(){
            try{if(readConnection!=null)readConnection.close();}
            catch(SQLException error){throw new RemoteError(error);}
            finally{try{if(writeConnection!=null)writeConnection.close();}catch(SQLException error){throw new RemoteError(error);}}
        }
    }
    /** 从完整 Job SQL 提取可选 INSERT 字段清单，保持写入列映射。 */
    private String insertColumns(Draft d) {
        if(!"FULL_SQL".equals(d.mode()))return "";
        Matcher m=Pattern.compile("(?is)\\bDO\\s+INSERT\\s+INTO\\s+[`\\w.]+\\s*(\\([^)]*\\))?").matcher(d.nativeSql());
        require(m.find(),"完整 SQL 无效"); return m.group(1)==null?"":" "+m.group(1);
    }
    /** 使用只读连接执行查询并限制返回行数，保存 Statement 以支持取消。 */
    @Override public QueryResult query(String id,String sql) {
        long started=System.nanoTime();
        try(Connection c=connect(true); Statement s=c.createStatement()) {
            s.setQueryTimeout(config.queryTimeoutSeconds());s.setMaxRows(config.queryMaxRows()+1);running.put(id,s);
            try(ResultSet rs=s.executeQuery(sql)) {
                List<String> columns=new ArrayList<>(); List<List<Object>> values=new ArrayList<>();
                for(int i=1;i<=rs.getMetaData().getColumnCount();i++)columns.add(rs.getMetaData().getColumnLabel(i));
                while(rs.next()) {List<Object> row=new ArrayList<>();for(int i=1;i<=columns.size();i++){String value=rs.getString(i);row.add(value);}values.add(row);}
                boolean truncated=values.size()>config.queryMaxRows();if(truncated)values.removeLast();
                return new QueryResult(columns,values,(System.nanoTime()-started)/1000000,truncated,Instant.now().toString(),false);
            }
        }catch(SQLException e){throw new RemoteError(e);}finally{running.remove(id);}
    }
    /** 尝试取消正在执行的只读查询，不提交新的业务写入。 */
    @Override public void cancel(String id){Statement s=running.get(id);if(s!=null)try{s.cancel();}catch(SQLException e){throw new RemoteError(e);}}
    /** 读取 Doris 原生 INSERT Job 并转成平台使用的状态模型。 */
    @Override public List<NativeJob> jobsForIds(List<String> ids){
        require(ids.size()<=100&&ids.stream().allMatch(id->id.matches("[0-9]+")),"Job ID 无效");if(ids.isEmpty())return List.of();
        return rows("SELECT * FROM JOBS(\"type\"=\"insert\") WHERE Id IN ("+String.join(",",ids)+")",false).stream().map(r->new NativeJob(field(r,"Id"),field(r,"Name"),field(r,"Status"),field(r,"ExecuteSql"))).toList();
    }
    @Override public List<NativeJob> jobs(){return rows("SELECT * FROM JOBS(\"type\"=\"insert\")",false).stream().map(r->new NativeJob(field(r,"Id"),field(r,"Name"),field(r,"Status"),field(r,"ExecuteSql"))).toList();}
    /** 创建 Doris Job 并读取远端结果以确认其 ID 和名称。 */
    @Override public NativeJob create(String name,String ddl,String target){
        try(Connection c=connect(false);Statement s=c.createStatement()){
            s.setQueryTimeout(config.queryTimeoutSeconds());
            // Doris registers the job in the session's current database, even for a qualified INSERT target.
            String database;
            try(ResultSet rs=s.executeQuery("SELECT DATABASE()")){
                database=rs.next()?rs.getString(1):null;
            }
            if(blank(database)){
                String qualifiedTarget=policy.table(target);
                s.execute("USE "+qualifiedTarget.substring(0,qualifiedTarget.indexOf('.')));
            }
            s.execute(ddl);
        }catch(SQLException e){throw new RemoteError(e);}
        return jobs().stream().filter(j->j.name().equals(name)).findFirst().orElseThrow(()->new IllegalStateException("创建命令已发送，但尚未查到 Job，需确认结果"));
    }
    /** 核对远端身份后执行调度管理，并再次查询确认暂停、恢复或删除结果。 */
    @Override public void action(NativeJob job,String action){
        NativeJob now=jobs().stream().filter(j->j.id().equals(job.id())&&j.name().equals(job.name())).findFirst().orElseThrow(()->new IllegalArgumentException("原 Job 已变更，请重新加载"));
        policy.identifier(now.name()); require(Set.of("PAUSE","RESUME","DROP").contains(action),"操作无效");
        write(action+" JOB WHERE jobName = '"+now.name()+"'");
        Optional<NativeJob> after=jobs().stream().filter(j->j.id().equals(now.id())).findFirst();
        if("DROP".equals(action)){if(after.isPresent())throw new IllegalStateException("删除结果待确认");}
        else if(after.isEmpty()||!("PAUSE".equals(action)?"PAUSED":"RUNNING").equals(after.get().status()))throw new IllegalStateException("操作结果待确认，请重新加载");
    }
    /** 读取并缓存 FE 系统时区，用于解释未带偏移的 Task 时间。 */
    private ZoneId taskZone(){
        if(taskTimeZone==null)synchronized(this){if(taskTimeZone==null){
            var variables=rows("SHOW VARIABLES LIKE 'system_time_zone'",false);
            require(!variables.isEmpty(),"无法读取 Doris FE 系统时区");
            String value=field(variables.getFirst(),"Value");
            taskTimeZone=ZoneId.of("CST".equals(value)?"Asia/Shanghai":value);
        }}
        return taskTimeZone;
    }
    /** 为原生 Task 时间补上可追踪的时区偏移，同时保留原始时间文本。 */
    @Override public List<Map<String,Object>> normalizeTaskTimes(List<Map<String,Object>> tasks){
        if(tasks.isEmpty())return tasks;ZoneId zone=taskZone();
        return tasks.stream().map(source->{Map<String,Object> result=new LinkedHashMap<>(source);
            for(String column:List.of("CreateTime","StartTime","FinishTime")){
                String key=source.keySet().stream().filter(k->k.equalsIgnoreCase(column)).findFirst().orElse(null);
                if(key==null)continue;String value=Objects.toString(source.get(key),"");
                if(value.isBlank()||value.equals("NULL")||value.equals("\\N")||value.contains("T")||value.startsWith("0000-"))continue;
                try{result.put("source"+column,value);result.put(key,LocalDateTime.parse(value.replace(' ','T')).atZone(zone).toOffsetDateTime().toString());}
                catch(java.time.format.DateTimeParseException e){throw new IllegalArgumentException("无法解析 Doris Task 时间："+column);}
            }
            return result;
        }).toList();
    }
    /** 读取指定 Doris Job 的 Task，统一时间格式后返回。 */
    @Override public List<Map<String,Object>> tasks(String id){require(id.matches("[0-9]+"),"Job ID 无效");return normalizeTaskTimes(rows("SELECT * FROM TASKS(\"type\"=\"insert\") WHERE JobId = "+id+" ORDER BY CreateTime DESC",false));}
    /** 把上海业务日转换为远端查询边界，仅读取对应日期的 Task。 */
    @Override public List<Map<String,Object>> tasksForDay(String id,LocalDate day){
        require(id!=null&&id.matches("[0-9]+")&&day!=null,"Job ID 或日期无效");
        var format=java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        ZoneId zone=taskZone();
        String start=day.atStartOfDay(ZoneId.of("Asia/Shanghai")).withZoneSameInstant(zone).format(format);
        String end=day.plusDays(1).atStartOfDay(ZoneId.of("Asia/Shanghai")).withZoneSameInstant(zone).format(format);
        return normalizeTaskTimes(rows("SELECT * FROM TASKS(\"type\"=\"insert\") WHERE JobId = "+id
                +" AND CreateTime >= '"+start+"' AND CreateTime < '"+end+"' ORDER BY CreateTime DESC",false));
    }
    /** 查找已存在的独立日分区；需要建分区时要求走确认提交流程。 */
    @Override public String partition(String target,String dateColumn,LocalDate day){
        PartitionPlan plan=planPartition(target,dateColumn,day);
        require(plan.createSql()==null,"日分区尚未创建，请先提交回填以创建分区");return plan.name();
    }
    /** 读取目标表的分区元数据。 */
    private List<Map<String,Object>> partitionRows(String target){return rows("SHOW PARTITIONS FROM "+policy.table(target),false);}
    /** 将 DATE 或 DATETIME 分区边界转换为统一的本地时间类型。 */
    private LocalDateTime boundary(String value){
        return value.length()==10?LocalDate.parse(value).atStartOfDay():LocalDateTime.parse(value.replace(' ','T'));
    }
    /** 核对单列日范围并查找匹配分区，拒绝重叠或非独立日范围。 */
    private String existingPartition(List<Map<String,Object>> parts,String dateColumn,LocalDate day){
        List<String> matches=new ArrayList<>();
        for(var part:parts){
            require(field(part,"PartitionKey").replace("`","").trim().equals(dateColumn),"回填仅支持所选日期字段的单列范围分区");
            Matcher dates=Pattern.compile("\\d{4}-\\d{2}-\\d{2}(?:[ T]\\d{2}:\\d{2}:\\d{2})?").matcher(field(part,"Range"));
            List<LocalDateTime> bounds=new ArrayList<>();while(dates.find())bounds.add(boundary(dates.group()));
            require(bounds.size()==2,"无法识别分区边界，请核对目标表的日范围分区结构");
            boolean overlap=bounds.get(0).isBefore(day.plusDays(1).atStartOfDay())&&bounds.get(1).isAfter(day.atStartOfDay());
            if(!overlap)continue;
            require(bounds.get(0).equals(day.atStartOfDay())&&bounds.get(1).equals(day.plusDays(1).atStartOfDay()),"所选日期已有非独立日分区，不能按天覆盖或自动拆分");
            matches.add(field(part,"PartitionName"));
        }
        require(matches.size()<=1,"存在多个匹配日分区，请核对分区结构");
        if(matches.isEmpty())return null;policy.identifier(matches.getFirst());return matches.getFirst();
    }
    /** 只读检查分区和表结构，必要时生成待确认的建日分区 SQL。 */
    @Override public PartitionPlan planPartition(String target,String dateColumn,LocalDate day){
        return partitionPlan(target,dateColumn,day,partitionRows(target),sql->rows(sql,false));
    }
    private PartitionPlan partitionPlan(String target,String dateColumn,LocalDate day,List<Map<String,Object>> parts,
                                        java.util.function.Function<String,List<Map<String,Object>>> metadata){
        policy.table(target);policy.identifier(dateColumn);require(day!=null,"请选择业务日期");
        String existing=existingPartition(parts,dateColumn,day);
        if(existing!=null)return new PartitionPlan(existing,null);
        List<Map<String,Object>> definitions=metadata.apply("SHOW CREATE TABLE "+policy.table(target));
        require(definitions.size()==1,"无法读取目标表结构");
        String ddl=field(definitions.getFirst(),"Create Table");
        String col="`?"+Pattern.quote(dateColumn)+"`?";
        boolean dailyAuto=Pattern.compile("(?is)AUTO\\s+PARTITION\\s+BY\\s+RANGE\\s*\\(\\s*date_trunc\\s*\\(\\s*"+col+"\\s*,\\s*['\"]day['\"]\\s*\\)\\s*\\)").matcher(ddl).find();
        boolean manual= !Pattern.compile("(?i)AUTO\\s+PARTITION").matcher(ddl).find()
            &&Pattern.compile("(?is)PARTITION\\s+BY\\s+RANGE\\s*\\(\\s*"+col+"\\s*\\)").matcher(ddl).find();
        require(dailyAuto||manual,"自动建分区仅支持所选日期字段的单列日范围表，不支持月、小时、分钟或复合分区");
        boolean dateType=metadata.apply("DESC "+policy.table(target)).stream().anyMatch(r->field(r,"Field").equals(dateColumn)
            &&field(r,"Type").toUpperCase(Locale.ROOT).matches("DATE(?:V2)?|DATETIME(?:V2)?(?:\\(\\d+\\))?"));
        require(dateType,"业务日期字段必须是 DATE 或 DATETIME 类型");
        String name="p"+day.toString().replace("-","")+"000000";
        require(parts.stream().noneMatch(p->field(p,"PartitionName").equals(name)),"待创建分区名已被其他范围使用，请核对分区结构");
        String create="ALTER TABLE "+policy.table(target)+" ADD PARTITION IF NOT EXISTS "+policy.identifier(name)
            +" VALUES [('"+day+"'), ('"+day.plusDays(1)+"'));";
        return new PartitionPlan(name,create);
    }
    /** 按需创建日分区并重新核对边界；异常时先检查远端是否已经创建。 */
    @Override public String ensurePartition(String target,String dateColumn,LocalDate day){
        PartitionPlan plan=planPartition(target,dateColumn,day);if(plan.createSql()==null)return plan.name();
        try{write(plan.createSql());}catch(RemoteError error){
            // A concurrent create or a lost acknowledgement is safe only after checking the actual boundaries.
            String actual=existingPartition(partitionRows(target),dateColumn,day);
            if(plan.name().equals(actual))return actual;throw error;
        }
        String actual=existingPartition(partitionRows(target),dateColumn,day);
        require(plan.name().equals(actual),"建分区后未找到预期日范围，请重新加载核对");return actual;
    }
    /** 读取最新及今日分区，并实际查询今日分区是否至少有一行数据。 */
    @Override public TableOutput tableOutput(String target,String dateColumn,LocalDate day){
        policy.table(target);policy.identifier(dateColumn);
        var parts=partitionRows(target);String today=existingPartition(parts,dateColumn,day);
        String latest=parts.stream().max(Comparator.comparing(p->{
            Matcher matcher=Pattern.compile("\\d{4}-\\d{2}-\\d{2}(?:[ T]\\d{2}:\\d{2}:\\d{2})?").matcher(field(p,"Range"));
            String bound="";while(matcher.find())bound=matcher.group();return bound;
        })).map(p->field(p,"PartitionName")).orElse(null);
        if(today==null)return new TableOutput(target,null,latest,false,null);
        var present=rows("SELECT 1 AS present FROM "+policy.table(target)+" PARTITION ("+policy.identifier(today)+") LIMIT 1",true);
        return new TableOutput(target,today,latest,!present.isEmpty(),null);
    }
    /** 通过管理连接提交单条 SQL，受查询超时限制。 */
    @Override public void write(String sql){try(Connection c=connect(false);Statement s=c.createStatement()){s.setQueryTimeout(config.queryTimeoutSeconds());s.execute(sql);}catch(SQLException e){throw new RemoteError(e);}}
    /** 在同一 JDBC 批次中提交多条独立 SQL，分别保留执行结果。 */
    @Override public List<WriteResult> writeBatch(List<String> statements){
        try(Connection c=connect(false);Statement s=c.createStatement()){
            s.setQueryTimeout(config.queryTimeoutSeconds());for(String sql:statements)s.addBatch(sql);
            try{int[] counts=s.executeBatch();return batchResults(statements.size(),counts,null);}
            catch(BatchUpdateException e){return batchResults(statements.size(),e.getUpdateCounts(),e);}
        }catch(SQLException e){throw new RemoteError(e);}
    }
    /** 解释 JDBC 批次返回值；缺少结果的语句保持运行中，等待远端核对。 */
    private List<WriteResult> batchResults(int size,int[] counts,SQLException error){
        List<WriteResult> results=new ArrayList<>();
        for(int i=0;i<size;i++){
            if(i<counts.length&&(counts[i]>=0||counts[i]==Statement.SUCCESS_NO_INFO))results.add(new WriteResult("SUCCEEDED",null,null,null));
            else if(i<counts.length&&counts[i]==Statement.EXECUTE_FAILED)results.add(new WriteResult("FAILED",error==null?"JDBC 返回该语句执行失败":redact(error.getMessage()),error==null?null:error.getErrorCode(),error==null?null:error.getSQLState()));
            else results.add(new WriteResult("RUNNING",error==null?"驱动未返回该语句的结果，将向 Doris 查询":redact(error.getMessage()),error==null?null:error.getErrorCode(),error==null?null:error.getSQLState()));
        }
        return results;
    }
    /** 按目标库和 Label 查询写入状态；未查到时保持运行中，不重新提交 SQL。 */
    @Override public WriteResult writeStatus(String target,String label){
        policy.table(target);policy.identifier(label);
        String database=policy.identifier(target.split("\\.")[0]);
        List<Map<String,Object>> loads=rows("SHOW LOAD FROM "+database+" WHERE LABEL = '"+label+"' ORDER BY CreateTime DESC LIMIT 1",false);
        if(loads.isEmpty())return new WriteResult("RUNNING","Doris 暂未返回该 Label 的执行记录，将在下次加载时继续查询",null,null);
        Map<String,Object> load=loads.getFirst();String state=field(load,"State").toUpperCase(Locale.ROOT);
        return switch(state){
            case "FINISHED" -> new WriteResult("SUCCEEDED",null,null,null);
            case "CANCELLED" -> new WriteResult("FAILED",field(load,"ErrorMsg"),null,null);
            default -> new WriteResult("RUNNING",null,null,null);
        };
    }
    public static class RemoteError extends RuntimeException {
        public final int code;public final String sqlState;
        /** 封装 Doris 错误码和 SQLState，并对错误文本进行凭证脱敏。 */
        public RemoteError(SQLException e){super(redact(e.getMessage()),e);code=e.getErrorCode();sqlState=e.getSQLState();}
        /** 判断连接或超时类异常是否意味着远端执行结果尚不能确认。 */
        public boolean uncertain(){return sqlState==null||sqlState.startsWith("08")||sqlState.startsWith("HYT")||getCause() instanceof SQLTimeoutException;}
    }
    /** 屏蔽错误文本中可识别的密码、令牌和密钥值。 */
    public static String redact(String text){return text==null?"未提供":text.replaceAll("(?i)(password|passwd|token|secret)(\\s*[=:]\\s*)[^\\s;,&]+","$1$2***");}
}
