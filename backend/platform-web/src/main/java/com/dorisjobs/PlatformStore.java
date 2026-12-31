package com.dorisjobs;

import com.dorisjobs.doris.DorisGateway;

import static com.dorisjobs.model.Models.*;
import static com.dorisjobs.sql.SqlPolicy.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

@Repository
@org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
public class PlatformStore {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;
    /** 注入所需依赖，初始化本组件使用的执行资源和配置。 */
    public PlatformStore(JdbcTemplate db, ObjectMapper mapper, TransactionTemplate transactions) { this.db=db;this.mapper=mapper;this.transactions=transactions;
        boolean h2=Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->c.getMetaData().getDatabaseProductName().equals("H2")));
        if(h2){db.execute("CREATE ALIAS IF NOT EXISTS JSON_EXTRACT FOR 'com.dorisjobs.BrowseController.extract'");db.execute("CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE FOR 'com.dorisjobs.BrowseController.unquote'");}
        if (!h2) return;
        boolean indexedOwner=Boolean.TRUE.equals(db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->{try(var rs=c.getMetaData().getColumns(c.getCatalog(),null,"operation_request","platform_job_id")){return rs.next();}}));
        if(!indexedOwner)db.execute("ALTER TABLE operation_request ADD COLUMN platform_job_id VARCHAR(64) GENERATED ALWAYS AS (JSON_UNQUOTE(JSON_EXTRACT(request_payload,'$.jobId')))"+(h2?"":" STORED"));
    }
    /** 在平台数据库事务中执行工作；异常时由事务管理器回滚。 */
    public <T> T tx(Supplier<T> work){return transactions.execute(status->work.get());}
    /** 将对象序列化为 JSON，用于保存配置和操作快照。 */
    public String json(Object value){try{return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
    /** 将 JSON 字符串还原为指定 Java 类型，损坏记录统一抛出读取异常。 */
    public <T>T read(String value,Class<T> type){try{return mapper.readValue(value,type);}catch(Exception e){throw new IllegalStateException("平台记录无法读取",e);}}
    /** 将 JSON 对象还原为 Map，供历史配置与请求载荷读取。 */
    public Map<String,Object> object(String value){try{return mapper.readValue(value,new TypeReference<>(){});}catch(Exception e){throw new IllegalStateException("平台记录无法读取",e);}}
    /** 按目标类型转换对象，恢复反序列化后的业务模型。 */
    public <T>T convert(Object value,Class<T> type){return mapper.convertValue(value,type);}
    /** 将历史标签数据转换为 List<Tag>；没有快照时返回空列表，不读取当前标签。 */
    public List<Tag> tagSnapshot(Object value){if(value==null)return List.of();return mapper.convertValue(value,new TypeReference<>(){});}
    /** 计算文本的 SHA-256 摘要，用于数据库中的内容或请求标识。 */
    public static byte[] hash(String text){try{return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));}catch(Exception e){throw new IllegalStateException(e);}}
    /** 执行带参数的 INSERT 并取得数据库生成的主键。 */
    private long insert(String sql,Object... args){
        GeneratedKeyHolder keys=new GeneratedKeyHolder();
        db.update(c->{PreparedStatement s=c.prepareStatement(sql,Statement.RETURN_GENERATED_KEYS);for(int i=0;i<args.length;i++)s.setObject(i+1,args[i]);return s;},keys);
        return Objects.requireNonNull(keys.getKeys()).values().stream().filter(Number.class::isInstance).map(Number.class::cast).findFirst().orElseThrow().longValue();
    }
    /** 每个业务日只保留最新统计，汇总和明细在同一事务内替换。 */
    public synchronized Map<String,Object> saveOverview(Map<String,Object> snapshot){return tx(()->{
        var existing=db.query("SELECT snapshot_id FROM daily_overview_snapshot WHERE business_date=? FOR UPDATE",(r,n)->r.getLong(1),snapshot.get("date"));
        long id;
        if(existing.isEmpty())id=insert("INSERT INTO daily_overview_snapshot(business_date,snapshot_json) VALUES(?,?)",snapshot.get("date"),json(snapshot));
        else{
            id=existing.getFirst();
            db.update("UPDATE daily_overview_snapshot SET snapshot_json=?,captured_at=CURRENT_TIMESTAMP WHERE snapshot_id=?",json(snapshot),id);
            db.update("DELETE FROM overview_job_detail WHERE snapshot_id=?",id);
        }
        saveOverviewRows(""+id,snapshot.get("jobs"));Map<String,Object> result=new LinkedHashMap<>(snapshot);result.put("id",""+id);return result;
    });}
    private void saveOverviewRows(String id,Object raw){if(!(raw instanceof List<?> rows))return;int index=0;for(Object value:rows){var row=object(json(value));db.update("INSERT INTO overview_job_detail(snapshot_id,ordinal_no,job_id,name,target,status,has_data,row_json) VALUES(?,?,?,?,?,?,?,?)",id,index++,row.get("jobId"),row.get("name"),row.get("target"),row.get("latestStatus"),Boolean.TRUE.equals(row.get("dataExcluded"))?"excluded":row.get("hasTodayData")==null?"unknown":row.get("hasTodayData").toString(),json(row));}}
    public synchronized void ensureOverviewDetails(String id){
        if(db.queryForObject("SELECT COUNT(*) FROM overview_job_detail WHERE snapshot_id=?",Long.class,id)>0)return;
        var old=db.query("SELECT snapshot_json FROM daily_overview_snapshot WHERE snapshot_id=?",(r,n)->object(r.getString(1)),id);if(!old.isEmpty())tx(()->{saveOverviewRows(id,old.getFirst().get("jobs"));return null;});
    }
    /** 按业务日期读取唯一的最新统计结果，保留旧接口的列表返回格式。 */
    public List<Map<String,Object>> overviewHistory(java.time.LocalDate day){
        return db.query("SELECT snapshot_id,snapshot_json FROM daily_overview_snapshot WHERE business_date=? ORDER BY captured_at DESC,snapshot_id DESC LIMIT 1",(r,n)->{
            Map<String,Object> value=object(r.getString("snapshot_json"));value.put("id",r.getString("snapshot_id"));return value;
        },day);
    }
    /** 读取平台标签定义并按名称排序。 */
    public List<Tag> tags(){return db.query("SELECT * FROM tag_definition ORDER BY tag_name",(r,n)->readTag(r));}
    private static Tag readTag(ResultSet r) throws SQLException {
        return new Tag(r.getString("tag_id"),r.getString("tag_name"),r.getBoolean("enabled"),
                TagScope.valueOf(r.getString("tag_scope")));
    }

    public List<TagInfo> tagInfo() {
        return tagInfo("tag_definition t");
    }

    public ListPage<TagInfo> tagPage(int page, String search, TagScope scope) {
        var args = new ArrayList<Object>();
        String from = " FROM tag_definition WHERE 1=1";
        if (scope != null) {
            from += " AND tag_scope=?";
            args.add(scope.name());
        }
        if (!search.isBlank()) {
            from += " AND LOCATE(?,LOWER(tag_name))>0";
            args.add(ListPage.term(search));
        }
        String window = "(SELECT *" + from + " ORDER BY tag_name,tag_id" + ListPage.limit(page) + ") t";
        return new ListPage<>(tagInfo(window,args.toArray()),ListPage.count(db,from,args));
    }

    private List<TagInfo> tagInfo(String window, Object... args) {
        return db.query("""
                SELECT t.*,
                    (SELECT COUNT(*) FROM job_tag j WHERE j.tag_id=t.tag_id) job_count,
                    (SELECT COUNT(DISTINCT m.metric_id) FROM
                        (SELECT metric_id,tag_id FROM metric_tag UNION ALL SELECT metric_id,tag_id FROM metric_live_tag) m
                        WHERE m.tag_id=t.tag_id) metric_count
                FROM """ + " " + window + " ORDER BY t.tag_name,t.tag_id",(r,i)->{
            Tag tag=readTag(r);
            return new TagInfo(tag.id(),tag.name(),tag.enabled(),tag.scope(),r.getLong("job_count"),r.getLong("metric_count"));
        },args);
    }

    public Tag saveTag(String id,String name,boolean enabled) { return saveTag(id,name,enabled,null); }

    /** 未指定范围时，新标签默认通用，已有标签保留范围。 */
    public synchronized Tag saveTag(String id,String name,boolean enabled,TagScope scope){return tx(()->{
        require(name!=null&&!name.isBlank()&&name.trim().length()<=40,"标签名称必填，最多 40 字");
        String finalName=name.trim();
        require(tags().stream().noneMatch(t->!t.id().equals(id)&&t.name().equalsIgnoreCase(finalName)),"标签名称重复");
        if(id==null){
            var target=scope==null?TagScope.COMMON:scope;
            long key=insert("INSERT INTO tag_definition(tag_name,enabled,tag_scope) VALUES(?,?,?)",finalName,enabled,target.name());
            return new Tag(""+key,finalName,enabled,target);
        }
        require(db.update("UPDATE tag_definition SET tag_name=?,enabled=?,tag_scope=COALESCE(?,tag_scope) WHERE tag_id=?",
                finalName,enabled,scope==null?null:scope.name(),id)==1,"标签不存在");
        return db.queryForObject("SELECT * FROM tag_definition WHERE tag_id=?",(r,i)->readTag(r),id);
    });}
    /** 删除标签及当前 Job 引用，保留历史记录中的标签快照。 */
    public synchronized void deleteTag(String id){tx(()->{
        require(!db.queryForList("SELECT tag_id FROM tag_definition WHERE tag_id=? FOR UPDATE",id).isEmpty(),"标签不存在");
        require(db.queryForList("SELECT metric_id FROM metric_tag WHERE tag_id=? UNION SELECT metric_id FROM metric_live_tag WHERE tag_id=? LIMIT 1",id,id).isEmpty(),
                "标签已被指标引用，请先解除引用或停用标签");
        db.update("DELETE FROM job_tag WHERE tag_id=?",id);require(db.update("DELETE FROM tag_definition WHERE tag_id=?",id)==1,"标签不存在");return null;
    });}
    /** 读取 Job 当前关联的标签，不代表历史版本的标签。 */
    public List<Tag> currentTags(String jobId){return db.query("SELECT t.* FROM tag_definition t JOIN job_tag j ON j.tag_id=t.tag_id WHERE j.job_id=? ORDER BY tag_name",(r,n)->readTag(r),jobId);}
    /** 解析所选标签并检查可用性；停用标签只允许保留原关联。 */
    public List<Tag> checkedTags(String jobId,List<String> ids){
        List<Tag> available=tags(),old=jobId==null?List.of():currentTags(jobId); List<Tag> selected=new ArrayList<>();
        for(String id:new LinkedHashSet<>(ids)){
            Tag t=available.stream().filter(a->a.id().equals(id)).findFirst().orElseThrow(()->new IllegalArgumentException("标签已删除，请重新选择"));
            require(t.scope()!=TagScope.METRIC || old.stream().anyMatch(a->a.id().equals(id)),"指标专属标签不能新增到 Job");
            require(t.enabled()||old.stream().anyMatch(a->a.id().equals(id)),"停用标签不能新增关联");selected.add(t);
        }
        return selected;
    }
    /** 锁定 Job 并检查生效版本，仅更新当前标签关联，不创建发布版本。 */
    public synchronized void saveJobTags(String id,int baseVersion,List<Tag> tags){tx(()->{
        require(!db.queryForList("SELECT job_id FROM job_definition WHERE job_id=? FOR UPDATE",id).isEmpty(),"Job 不存在");
        Job job=jobSummary(id);require(job.version()==baseVersion,"生效版本已变化，请重新打开任务");
        require(!"DELETED".equals(job.status()),"已删除任务不能修改标签");
        checkedTags(id,tags.stream().map(Tag::id).toList());
        db.update("DELETE FROM job_tag WHERE job_id=?",id);
        for(Tag tag:tags)db.update("INSERT INTO job_tag(job_id,tag_id) VALUES(?,?)",id,tag.id());return null;
    });}
    /** 任务备注是平台属性，独立保存，不修改版本或 Doris 调度。 */
    public synchronized void saveJobDescription(String id,int baseVersion,String description){tx(()->{
        require(!db.queryForList("SELECT job_id FROM job_definition WHERE job_id=? FOR UPDATE",id).isEmpty(),"Job 不存在");
        Job job=jobSummary(id);require(job.version()==baseVersion,"生效版本已变化，请重新打开任务");
        require(!"DELETED".equals(job.status()),"已删除任务不能修改备注");
        db.update("UPDATE job_definition SET description=? WHERE job_id=?",description,id);return null;
    });}
    // Platform DATETIME fields are stored in UTC; expose an explicit offset to clients.
    /** 把平台库的 UTC DATETIME 转为带 Z 的时间字符串，避免客户端重复猜测时区。 */
    private String timestamp(ResultSet r,String column)throws SQLException {
        var value=r.getObject(column,java.time.LocalDateTime.class);
        return value==null?null:value.toInstant(java.time.ZoneOffset.UTC).toString();
    }
    /** 保存验证草稿、SQL 与凭证；尚不分配正式版本号，也不创建 Doris Job。 */
    public synchronized Validation saveValidated(Draft source,String nativeName,String ddl,String actor){return tx(()->{
        String jobId=source.jobId();
        if(blank(jobId))jobId=""+insert("INSERT INTO job_definition(job_name,owner_id) VALUES(?,?)",source.name(),actor);
        else require(!db.queryForList("SELECT job_id FROM job_definition WHERE job_id=? FOR UPDATE",jobId).isEmpty(),"Job 不存在");
        final String stableId=jobId;
        Job old=jobSummary(jobId);require(old.version()==source.baseVersion(),"生效版本已变化，请重新打开任务");require(!"DELETED".equals(old.status()),"已删除任务不能编辑");
        Draft d=new Draft(jobId,source.baseVersion(),source.name(),source.target(),source.dateColumn(),source.mode(),source.computeSql(),source.nativeSql(),source.schedule(),source.tagIds(),source.publishNote(),source.rollbackFrom(),source.description());
        if(source.description()!=null)db.update("UPDATE job_definition SET description=? WHERE job_id=?",source.description(),jobId);
        List<Tag> tags=checkedTags(jobId,d.tagIds());
        String token=UUID.randomUUID().toString();
        Map<String,Object> validation=new LinkedHashMap<>();validation.put("definition",d);validation.put("nativeName",nativeName);validation.put("ddl",ddl);validation.put("token",token);validation.put("createdAt",Instant.now().toString());
        long versionId=insert("INSERT INTO job_version(job_id,version_no,compute_sql,definition_mode,native_job_sql,schedule_config,execution_timezone,business_date_column,content_hash,validation_status,validation_result,created_by,tags_snapshot,publish_note) VALUES(?,?,?,?,?,?,?,?,?,'VALIDATED',?,?,?,?)",
            stableId,null,d.computeSql(),d.mode(),d.nativeSql(),json(d.schedule()),"Asia/Shanghai",d.dateColumn(),hash(json(d)),json(validation),actor,json(tags),d.publishNote());
        return new Validation(""+versionId,jobId,token,d,ddl);
    });}
    /** 读取指定版本的验证凭证及配置快照。 */
    public Map<String,Object> validation(String id){List<Map<String,Object>> rows=db.queryForList("SELECT validation_result FROM job_version WHERE version_id=? AND validation_status='VALIDATED'",id);require(!rows.isEmpty(),"验证记录不存在");return object(Objects.toString(rows.getFirst().get("validation_result")));}
    /** 按版本 ID 查询版本，不存在时报告业务错误。 */
    public Version version(String id){return versionsBy("WHERE v.version_id=?",id).stream().findFirst().orElseThrow(()->new IllegalArgumentException("版本不存在"));}
    public Version publishedVersion(String jobId,int number){return versionsBy("WHERE v.job_id=? AND v.version_no="+number+" AND v.published_at IS NOT NULL",jobId).stream().findFirst().orElseThrow(()->new IllegalArgumentException("请选择已发布版本"));}
    public List<Job> currentJobs(){List<Job> result=new ArrayList<>();long after=0;for(;;){var batch=jobsWhere(false," WHERE job_id>? ORDER BY job_id LIMIT 100",after);if(batch.isEmpty())break;result.addAll(batch);after=Long.parseLong(batch.getLast().id());}return result;}
    /** 读取某个 Job 的版本配置，按创建时间倒序返回。 */
    public List<Version> versions(String jobId){return versionsBy("WHERE v.job_id=? ORDER BY v.created_at DESC,v.version_id DESC",jobId);}
    /** 复用版本查询与行映射；where 仅供内部固定 SQL 片段使用，value 通过占位符绑定。 */
    private List<Version> versionsBy(String where,String value){return db.query("SELECT v.*,b.doris_job_id FROM job_version v LEFT JOIN doris_job_binding b ON b.version_id=v.version_id "+where,(r,n)->{
        Map<String,Object> data=object(r.getString("validation_result"));
        Draft draft=convert(data.get("definition"),Draft.class);
        Draft definition=new Draft(draft.jobId(),draft.baseVersion(),draft.name(),draft.target(),draft.dateColumn(),draft.mode(),draft.computeSql(),draft.nativeSql(),draft.schedule(),draft.tagIds(),r.getString("publish_note"),draft.rollbackFrom(),draft.description());
        return new Version(r.getString("version_id"),r.getInt("version_no"),definition,Objects.toString(data.get("ddl"),""),Objects.toString(data.get("nativeName"),""),r.getString("doris_job_id"),timestamp(r,"published_at"),tagSnapshot(objectOrList(r.getString("tags_snapshot"))));
    },value);}
    /** 还原 JSON 对象或列表；空值按空列表处理。 */
    private Object objectOrList(String json){try{return json==null?List.of():mapper.readValue(json,Object.class);}catch(Exception e){throw new IllegalStateException(e);}}
    /** 组装 Job、当前版本、标签和逻辑状态，读取平台保存的数据。 */
    public List<Job> jobs(){return jobsWhere(" ORDER BY created_at DESC,job_id DESC");}
    public Job jobSummary(String id){return jobsWhere(false," WHERE job_id=?",id).stream().findFirst().orElseThrow(()->new IllegalArgumentException("Job 不存在"));}
    private List<Job> jobsWhere(String suffix,Object... args){return jobsWhere(true,suffix,args);}
    private List<Job> jobsWhere(boolean history,String suffix,Object... args){return db.query("SELECT * FROM job_definition"+suffix,(r,n)->{
        String id=r.getString("job_id");List<Version> versions=history?versions(id):versionsBy("WHERE v.job_id=? AND (v.version_id=(SELECT MAX(x.version_id) FROM job_version x WHERE x.job_id=v.job_id) OR v.version_id IN (SELECT b2.version_id FROM doris_job_binding b2 JOIN target_activation a2 ON a2.binding_id=b2.binding_id WHERE b2.job_id=v.job_id)) ORDER BY v.created_at DESC,v.version_id DESC",id);
        List<Map<String,Object>> active=db.queryForList("SELECT b.* FROM doris_job_binding b JOIN target_activation a ON a.binding_id=b.binding_id WHERE b.job_id=?",id);
        Version current=active.isEmpty()?null:versions.stream().filter(v->v.id().equals(Objects.toString(active.getFirst().get("version_id")))).findFirst().orElse(null);
        String status=current==null?"DRAFT":"RUNNING";
        // 仅该 Job 最新的成功管理动作决定缓存状态，实时状态由 Doris 重载覆盖。
        List<Operation> recent=jobManagementOperations(id);
        if(!recent.isEmpty())status=switch(recent.getFirst().type()){case "PAUSE"->"PAUSED";case "DELETE"->"DELETED";default->current==null?"DRAFT":"RUNNING";};
        Draft latest=versions.isEmpty()?null:versions.getFirst().definition();
        return new Job(id,r.getString("job_name"),current==null?(latest==null?"":latest.target()):current.definition().target(),status,current==null?0:current.number(),current==null?null:current.nativeName(),current==null?null:current.nativeId(),timestamp(r,"created_at"),currentTags(id),versions,Objects.toString(r.getString("description"),""));
    },args);}
    /** 查找指定平台 Job，不存在时报告业务错误。 */
    public Job job(String id){return jobsWhere(" WHERE job_id=?",id).stream().findFirst().orElseThrow(()->new IllegalArgumentException("Job 不存在"));}
    /** 按操作者和请求键去重，检查任务及目标表冲突后持久化操作请求。 */
    public synchronized Operation begin(String key,String actor,String type,Map<String,Object> payload){return tx(()->{
        require(key!=null&&key.matches("[A-Za-z0-9_-]{8,100}"),"请提供有效的请求去重标识");
        String text=json(payload);byte[] digest=hash(text);
        List<Map<String,Object>> old=db.queryForList("SELECT request_id,payload_hash FROM operation_request WHERE cluster_id='default' AND actor_id=? AND idempotency_key=?",actor,key.getBytes(StandardCharsets.UTF_8));
        if(!old.isEmpty()){require(MessageDigest.isEqual(digest,(byte[])old.getFirst().get("payload_hash")),"相同请求标识不能用于不同内容");return operation(Objects.toString(old.getFirst().get("request_id")));}
        String target=Objects.toString(payload.get("target"),""),jobId=Objects.toString(payload.get("jobId"),"");
        for(Operation op:activeOperations())
            require((blank(jobId)||!jobId.equals(op.jobId()))&&(blank(target)||!target.equals(op.target())),"该任务或目标表已有未完成操作，请先确认执行结果");
        long id=insert("INSERT INTO operation_request(cluster_id,actor_id,idempotency_key,payload_hash,operation_type,target_table,request_payload,status) VALUES('default',?,?,?,?,?,?,'QUEUED')",actor,key.getBytes(StandardCharsets.UTF_8),digest,type,target,text);
        return operation(""+id);
    });}
    /** 读取单个操作及其载荷，先校验请求 ID 格式。 */
    public Operation operation(String id){
        require(id!=null&&id.matches("[0-9]+"),"操作记录不存在");
        return db.query("SELECT * FROM operation_request WHERE request_id=?",this::operationRow,id).stream().findFirst().orElseThrow(()->new IllegalArgumentException("操作记录不存在"));
    }
    public Operation operationWithoutDates(String id){return db.query("SELECT request_id,operation_type,target_table,status,created_at,finished_at,error_message,JSON_REMOVE(request_payload,'$.steps') AS request_payload FROM operation_request WHERE request_id=?",this::operationRow,id).stream().findFirst().orElseThrow(()->new IllegalArgumentException("操作记录不存在"));}
    /** 查找同一操作者已经提交的请求，供重复提交直接复用结果。 */
    public Optional<Operation> byKey(String key,String actor){return db.query("SELECT request_id FROM operation_request WHERE cluster_id='default' AND actor_id=? AND idempotency_key=?",(r,n)->r.getString(1),actor,key.getBytes(StandardCharsets.UTF_8)).stream().findFirst().map(this::operation);}
    /** 先在 SQL 中排除运行和回填记录；管理动作的 Job 归属仍从既有 JSON 中解析。 */
    private List<Operation> jobManagementOperations(String id){
        require(id!=null&&id.matches("[0-9]+"),"Job ID 无效");
        return db.query("SELECT * FROM operation_request WHERE status='SUCCEEDED' AND operation_type IN ('PAUSE','RESUME','DELETE','PUBLISH','ROLLBACK') AND platform_job_id=? ORDER BY created_at DESC,request_id DESC LIMIT 1",this::operationRow,id);
    }
    /** 仅查询进行中的请求，用于冲突检查。 */
    public List<Operation> activeOperations(){return db.query("SELECT * FROM operation_request WHERE status IN ('RUNNING','QUEUED','PENDING_CONFIRMATION') ORDER BY request_id DESC",this::operationRow);}
    public List<Operation> trackedBackfills(){return db.query("SELECT * FROM operation_request WHERE operation_type='BACKFILL' AND (status IN ('RUNNING','QUEUED') OR JSON_EXTRACT(request_payload,'$.pausedJobs') IS NOT NULL)",this::operationRow);}
    public List<Operation> pendingPublishRestores(){return db.query("SELECT * FROM operation_request WHERE operation_type IN ('PUBLISH','ROLLBACK') AND JSON_EXTRACT(request_payload,'$.publishPausedJob') IS NOT NULL",this::operationRow);}
    /** 只读取本日可能影响成功统计的操作，包含正式回填，排除发布和管理操作。 */
    public List<Operation> overviewOperations(java.time.LocalDate day){
        var start=day.atStartOfDay().minusHours(8);var end=start.plusDays(1);
        return db.query("SELECT * FROM operation_request WHERE operation_type IN ('MANUAL_RUN','TASK_RETRY','BACKFILL') AND ((finished_at>=? AND finished_at<?) OR (finished_at IS NULL AND created_at>=? AND created_at<?))",this::operationRow,start,end,start,end);
    }
    /** 概览只装载当前配置和历史原生 ID，历史 SQL 不参与统计。 */
    public List<Job> overviewJobs(){
        List<Job> result=new ArrayList<>();long after=0;
        String last="(SELECT o.operation_type FROM operation_request o WHERE o.status='SUCCEEDED' AND o.operation_type IN ('PAUSE','RESUME','DELETE','PUBLISH','ROLLBACK') AND o.platform_job_id=CAST(d.job_id AS CHAR) ORDER BY o.created_at DESC,o.request_id DESC LIMIT 1)";
        for(;;){var batch=db.query("SELECT d.job_id,d.job_name,d.created_at,b.version_id,b.doris_job_id,b.doris_job_name,v.version_no,v.business_date_column,t.db_name,t.table_name,"+last+" AS management FROM job_definition d LEFT JOIN target_activation a ON a.target_id IN (SELECT x.target_id FROM target_binding x WHERE x.job_id=d.job_id) LEFT JOIN doris_job_binding b ON b.binding_id=a.binding_id LEFT JOIN job_version v ON v.version_id=b.version_id LEFT JOIN target_binding t ON t.target_id=a.target_id WHERE d.job_id>? ORDER BY d.job_id LIMIT 100",(r,n)->{
                String id=r.getString("job_id"),target=r.getString("db_name")==null?"":r.getString("db_name")+"."+r.getString("table_name");
                int number=r.getInt("version_no");String status="DELETE".equals(r.getString("management"))?"DELETED":number==0?"DRAFT":"PAUSE".equals(r.getString("management"))?"PAUSED":"RUNNING";
                Draft definition=new Draft(id,number,r.getString("job_name"),target,r.getString("business_date_column"),"TEMPLATE","","",null,List.of(),"",null);
                List<Version> versions=new ArrayList<>();if(number>0)versions.add(new Version(r.getString("version_id"),number,definition,null,r.getString("doris_job_name"),r.getString("doris_job_id"),"saved",List.of()));
                return new Job(id,r.getString("job_name"),target,status,number,r.getString("doris_job_name"),r.getString("doris_job_id"),timestamp(r,"created_at"),List.of(),versions);
            },after);if(batch.isEmpty())break;
            long upper=Long.parseLong(batch.getLast().id());
            Map<String,List<Version>> bindings=new HashMap<>();db.query("SELECT b.job_id,b.version_id,v.version_no,b.doris_job_id FROM doris_job_binding b JOIN job_version v ON v.version_id=b.version_id WHERE b.job_id>? AND b.job_id<=? AND v.published_at IS NOT NULL",(org.springframework.jdbc.core.RowCallbackHandler)r->{bindings.computeIfAbsent(r.getString(1),k->new ArrayList<>()).add(new Version(r.getString(2),r.getInt(3),null,null,null,r.getString(4),"saved",List.of()));},after,upper);
            for(Job job:batch){job.versions().addAll(bindings.getOrDefault(job.id(),List.of()));result.add(job);}after=upper;
        }return result;
    }
    /** 按创建时间倒序读取操作历史。 */
    public List<Operation> operations(){return db.query("SELECT * FROM operation_request ORDER BY created_at DESC,request_id DESC",this::operationRow);}
    public List<Operation> trackedManualRuns(){return db.query("SELECT * FROM operation_request WHERE operation_type='MANUAL_RUN' AND (status IN ('RUNNING','QUEUED','PENDING_CONFIRMATION') OR JSON_UNQUOTE(JSON_EXTRACT(request_payload,'$.sourcePaused'))='true')",this::operationRow).stream().filter(op->Set.of("RUNNING","QUEUED","PENDING_CONFIRMATION").contains(op.status())||Boolean.TRUE.equals(op.payload().get("sourcePaused"))).toList();}
    /** 读取 Job 自动重跑请求，供后台恢复跟踪。 */
    public List<Operation> jobRetryOperations(){return db.query("SELECT * FROM operation_request WHERE operation_type='TASK_RETRY' AND (status IN ('QUEUED','RUNNING') OR JSON_UNQUOTE(JSON_EXTRACT(request_payload,'$.sourcePaused'))='true') ORDER BY request_id DESC",this::operationRow);}
    /** 将数据库一行还原为操作对象，并恢复状态、载荷及标签快照。 */
    private Operation operationRow(ResultSet r,int row) throws SQLException {
        Map<String,Object> p=object(r.getString("request_payload"));Object v=p.get("version");
        if("PARTIAL_FAILURE".equals(p.get("summaryStatus")))p.put("summaryStatus","FAILED");
        String error=r.getString("error_message");
        if(Boolean.TRUE.equals(p.get("example"))&&"示例数据：回填部分失败".equals(error))error="示例数据：回填失败";
        return new Operation(r.getString("request_id"),r.getString("operation_type"),Objects.toString(p.get("jobId"),""),Objects.toString(p.get("name"),""),r.getString("target_table"),v instanceof Number?((Number)v).intValue():null,r.getString("status"),timestamp(r,"created_at"),timestamp(r,"finished_at"),error,p,tagSnapshot(p.get("tags")));
    }
    /** 持久化操作状态、错误和载荷，维护完成时间。 */
    public void updateOperation(String id,String status,String error,Map<String,Object> payload){
        if("SUCCEEDED".equals(status)&&payload.get("jobId")!=null){var types=db.query("SELECT operation_type FROM operation_request WHERE request_id=?",(r,n)->r.getString(1),id);if(!types.isEmpty()&&Set.of("PUBLISH","ROLLBACK","PAUSE","RESUME","DELETE").contains(types.getFirst()))db.update("DELETE FROM job_runtime_state WHERE native_id IN (SELECT doris_job_id FROM doris_job_binding WHERE job_id=?)",payload.get("jobId"));}
        db.update("UPDATE operation_request SET status=?,error_message=?,request_payload=?,updated_at=CURRENT_TIMESTAMP,finished_at=CASE WHEN ? IN ('SUCCEEDED','FAILED','STOPPED') THEN COALESCE(finished_at,CURRENT_TIMESTAMP) ELSE NULL END WHERE request_id=?",status,error,json(payload),status,id);}
    /** 保存操作步骤的执行证据；同一请求、步骤和尝试次数更新同一条记录。 */
    public void step(String id,String code,String sql,String status,String error){step(id,code,1,sql,status,error);}
    /** 保存操作步骤的执行证据；同一请求、步骤和尝试次数更新同一条记录。 */
    public void step(String id,String code,int attempt,String sql,String status,String error){
        require(attempt>0,"步骤尝试次数必须大于零");
        db.update("INSERT INTO operation_step(request_id,step_code,attempt_no,sql_snapshot,status,error_message,submitted_at,finished_at) "
            +"VALUES(?,?,?,?,?,?,CASE WHEN ?='RUNNING' THEN CURRENT_TIMESTAMP ELSE NULL END,CASE WHEN ? IN ('SUCCEEDED','FAILED') THEN CURRENT_TIMESTAMP ELSE NULL END) "
            +"ON DUPLICATE KEY UPDATE sql_snapshot=COALESCE(VALUES(sql_snapshot),sql_snapshot),status=VALUES(status),error_message=VALUES(error_message),"
            +"submitted_at=COALESCE(submitted_at,VALUES(submitted_at)),finished_at=COALESCE(finished_at,VALUES(finished_at))",
            id,code,attempt,sql,status,error,status,status);
    }
    /** 按步骤顺序读取操作 SQL、状态、错误和时间。 */
    public List<Map<String,Object>> steps(String id){return db.queryForList("SELECT step_code,attempt_no,sql_snapshot,status,error_message,created_at,submitted_at,finished_at FROM operation_step WHERE request_id=? ORDER BY step_id",id);}
    /** 将服务中断时未确认的管理请求标为待确认，不直接重发远端写入。 */
    public void recoverInterrupted(){db.update("UPDATE operation_request SET status='PENDING_CONFIRMATION',error_message='服务中断，请核对 Doris 执行结果后确认；未自动重发写入' WHERE status IN ('RUNNING','QUEUED') AND operation_type NOT IN ('BACKFILL','TASK_RETRY')");}
    /** 发布确认成功后，在事务和 Job 行锁内分配正式版本号并激活新绑定。 */
    public synchronized Version activate(Version version,DorisGateway.NativeJob nativeJob,List<Tag> tags,String note){return tx(()->{
        Draft d=version.definition();
        require(!db.queryForList("SELECT job_id FROM job_definition WHERE job_id=? FOR UPDATE",d.jobId()).isEmpty(),"Job 不存在");
        Job old=job(d.jobId());require(old.version()==d.baseVersion(),"发布期间生效版本发生变化");
        require(version(version.id()).publishedAt()==null,"该草稿已发布");
        int number=Objects.requireNonNull(db.queryForObject("SELECT COALESCE(MAX(version_no),0)+1 FROM job_version WHERE job_id=? AND published_at IS NOT NULL",Integer.class,d.jobId()));
        String[] table=d.target().split("\\.");List<Map<String,Object>> existing=db.queryForList("SELECT * FROM target_binding WHERE cluster_id='default' AND catalog_name='internal' AND db_name=? AND table_name=? AND job_id=?",table[0],table[1],d.jobId());
        long target;
        if(existing.isEmpty())target=insert("INSERT INTO target_binding(job_id,cluster_id,catalog_name,db_name,table_name,environment) VALUES(?,'default','internal',?,?,'PROD')",d.jobId(),table[0],table[1]);
        else{require(Objects.toString(existing.getFirst().get("job_id")).equals(d.jobId()),"该目标表已由其他 Job 管理");target=((Number)existing.getFirst().get("target_id")).longValue();}
        List<Long> oldTargets=db.query("SELECT target_id FROM doris_job_binding WHERE job_id=? AND retired_at IS NULL",(r,n)->r.getLong(1),d.jobId());
        for(Long t:oldTargets)db.update("DELETE FROM target_activation WHERE target_id=?",t);
        db.update("UPDATE doris_job_binding SET retired_at=CURRENT_TIMESTAMP WHERE job_id=? AND retired_at IS NULL",d.jobId());
        long binding=insert("INSERT INTO doris_job_binding(target_id,job_id,version_id,cluster_id,doris_job_id,doris_job_name) VALUES(?,?,?,'default',?,?)",target,d.jobId(),version.id(),nativeJob.id(),nativeJob.name());
        db.update("INSERT INTO target_activation(target_id,binding_id) VALUES(?,?)",target,binding);
        db.update("UPDATE job_version SET version_no=?,published_at=CURRENT_TIMESTAMP,tags_snapshot=?,publish_note=? WHERE version_id=?",number,json(tags),note,version.id());
        db.update("UPDATE job_definition SET job_name=? WHERE job_id=?",d.name(),d.jobId());
        db.update("DELETE FROM job_tag WHERE job_id=?",d.jobId());for(Tag tag:tags)db.update("INSERT INTO job_tag(job_id,tag_id) VALUES(?,?)",d.jobId(),tag.id());return version(version.id());
    });}
    /** 退役 Job 当前的 Doris 绑定，保留原绑定历史。 */
    public void invalidateJobRuntimeState(String nativeId){db.update("DELETE FROM job_runtime_state WHERE native_id=?",nativeId);}
    public void retire(String jobId){tx(()->{for(Long target:db.query("SELECT target_id FROM doris_job_binding WHERE job_id=? AND retired_at IS NULL",(r,n)->r.getLong(1),jobId))db.update("DELETE FROM target_activation WHERE target_id=?",target);db.update("UPDATE doris_job_binding SET retired_at=CURRENT_TIMESTAMP WHERE job_id=? AND retired_at IS NULL",jobId);return null;});}
    static java.time.LocalDateTime taskTimestamp(String value){
        if(value==null||value.isBlank())return null;
        try{return java.time.LocalDateTime.ofInstant(java.time.OffsetDateTime.parse(value.replace(' ','T')).toInstant(),java.time.ZoneOffset.UTC);}catch(Exception e){try{return java.time.LocalDateTime.parse(value.replace(' ','T')).minusHours(8);}catch(Exception ignored){return null;}}
    }
    /** 同步 Doris Task 快照，保留平台可追溯的运行记录。 */
    public synchronized void saveTasks(Job job,List<Map<String,Object>> rows){
        for(var row:rows){String taskId=JdbcDorisGateway.field(row,"TaskId");if(!taskId.matches("[0-9]+"))continue;
            String nativeId=JdbcDorisGateway.field(row,"JobId");
            String fields=json(row),status=JdbcDorisGateway.field(row,"Status"),error=JdbcDorisGateway.field(row,"ErrorMsg");
            java.time.LocalDateTime created=taskTimestamp(JdbcDorisGateway.field(row,"CreateTime")),finished=taskTimestamp(JdbcDorisGateway.field(row,"FinishTime"));
            int count=db.update("UPDATE doris_task_snapshot SET native_status=?,error_message=?,native_fields=?,native_created_at=?,native_finished_at=?,synced_at=CURRENT_TIMESTAMP WHERE cluster_id='default' AND doris_job_id=? AND doris_task_id=?",status,error,fields,created,finished,nativeId,taskId);
            if(count==0)db.update("INSERT INTO doris_task_snapshot(cluster_id,doris_job_id,doris_task_id,doris_job_name,target_table,native_status,error_message,native_fields,native_created_at,native_finished_at) VALUES('default',?,?,?,?,?,?,?,?,?)",nativeId,taskId,job.nativeName(),job.target(),status,error,fields,created,finished);
        }
    }
    /** 读取平台保存的 Task 快照，并还原远端字段。 */
    public List<Map<String,Object>> taskSnapshotsForDay(java.time.LocalDate day){var start=day.atStartOfDay().minusHours(8);var end=start.plusDays(1);return db.query("SELECT native_fields,target_table FROM doris_task_snapshot WHERE (native_finished_at>=? AND native_finished_at<?) OR (native_finished_at IS NULL AND native_created_at>=? AND native_created_at<?)",(r,n)->{var row=object(r.getString(1));row.put("target",r.getString(2));return row;},start,end,start,end);}
    public List<Map<String,Object>> taskSnapshots(){return db.query("SELECT * FROM doris_task_snapshot ORDER BY synced_at DESC",(r,n)->{
        Map<String,Object> item=new LinkedHashMap<>(object(r.getString("native_fields")));item.put("syncedAt",timestamp(r,"synced_at"));item.put("target",r.getString("target_table"));return item;
    });}
    /** 保存回填范围和首次逐日尝试记录，与操作请求一起持久化。 */
    public void createBackfill(String requestId,BackfillPreview preview,Version version){tx(()->{
        Backfill b=preview.definition();db.update("INSERT INTO backfill_request(request_id,source_version_id,template_sql,template_mode,execution_mode,start_date,end_date_exclusive,preview_hash) VALUES(?,?,?,?,?,?,?,?)",requestId,version.id(),b.sql(),b.templateMode(),b.mode(),b.start(),b.end().plusDays(1),hash(json(preview)));
        for(BackfillStep step:preview.steps()){
            db.update("INSERT INTO backfill_partition(request_id,biz_date,partition_name) VALUES(?,?,?)",requestId,step.date(),step.partition());
            appendAttempt(requestId,preview.target(),step);
        }return null;
    });}
    /** 为某业务日期追加新的回填尝试及 SQL 证据。 */
    public void appendAttempt(String requestId,String target,BackfillStep step){
        long attempt=insert("INSERT INTO backfill_attempt(request_id,unit_key,attempt_no,cluster_id,db_name,label,sql_snapshot,status) VALUES(?,?,?,'default',?,?,?,?)",requestId,step.date(),step.attempt(),target.split("\\.")[0],step.label(),step.sql(),step.status());
        db.update("UPDATE backfill_partition SET current_attempt_id=? WHERE request_id=? AND biz_date=?",attempt,requestId,step.date());
    }
    /** 更新指定日期尝试的状态、错误证据和执行时间。 */
    public void updateAttempt(String requestId,BackfillStep step){db.update("UPDATE backfill_attempt SET status=?,error_message=?,evidence=?,submitted_at=CASE WHEN ? IN ('RUNNING','SUCCEEDED') THEN COALESCE(submitted_at,CURRENT_TIMESTAMP) ELSE submitted_at END,finished_at=CASE WHEN ? IN ('FAILED','SUCCEEDED','STOPPED') THEN COALESCE(finished_at,CURRENT_TIMESTAMP) ELSE NULL END WHERE request_id=? AND unit_key=? AND attempt_no=?",step.status(),step.error(),json(step),step.status(),step.status(),requestId,step.date(),step.attempt());}
}
