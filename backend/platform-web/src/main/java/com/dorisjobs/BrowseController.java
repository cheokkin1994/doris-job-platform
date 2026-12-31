package com.dorisjobs;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.sql.SqlPolicy;

import com.fasterxml.jackson.databind.ObjectMapper;
import static com.dorisjobs.model.Models.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;

/** Read-only, bounded queries for screen lists. Business commands keep their own validation. */
@RestController
@RequestMapping("/api/browse")
@DependsOnDatabaseInitialization
public class BrowseController {
    private final JdbcTemplate db; private final PlatformStore store;private final DorisGateway doris;
    public BrowseController(JdbcTemplate db,PlatformStore store,DorisGateway doris){this.db=db;this.store=store;this.doris=doris;
        Boolean h2=db.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)c->c.getMetaData().getDatabaseProductName().equals("H2"));
        if(Boolean.TRUE.equals(h2)){
        db.execute("CREATE TABLE IF NOT EXISTS overview_job_detail(snapshot_id BIGINT NOT NULL,ordinal_no INT NOT NULL,job_id VARCHAR(64),name VARCHAR(256),target VARCHAR(576),status VARCHAR(40),has_data VARCHAR(16),row_json LONGTEXT NOT NULL,PRIMARY KEY(snapshot_id,ordinal_no))");
        db.execute("CREATE TABLE IF NOT EXISTS job_runtime_state(native_id BIGINT NOT NULL PRIMARY KEY,status VARCHAR(40) NOT NULL,checked_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        db.execute("CREATE ALIAS IF NOT EXISTS JSON_REMOVE FOR 'com.dorisjobs.BrowseController.remove'");db.execute("CREATE ALIAS IF NOT EXISTS JSON_EXTRACT FOR 'com.dorisjobs.BrowseController.extract'");db.execute("CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE FOR 'com.dorisjobs.BrowseController.unquote'");}
    }
    public static String remove(String text,String path){try{var node=new ObjectMapper().readTree(text);((com.fasterxml.jackson.databind.node.ObjectNode)node).remove(path.substring(2));return node.toString();}catch(Exception e){throw new IllegalArgumentException("载荷无效",e);}}
    public static String unquote(String s){return s;}
    public static String extract(String text,String path){try{var node=new ObjectMapper().readTree(text);for(String key:path.substring(2).split("\\."))node=node.path(key);return node.isMissingNode()||node.isNull()?null:node.isValueNode()?node.asText():node.toString();}catch(Exception e){return null;}}
    private static String j(String column,String path){return "JSON_UNQUOTE(JSON_EXTRACT("+column+", '$."+path+"'))";}
    private Map<String,Object> page(String sql,List<Object> args,int page,int size){return page(sql,args,page,size,false);}
    private Map<String,Object> page(String sql,List<Object> args,int page,int size,boolean ascending){
        return page(sql,args,page,size,ascending,null);
    }

    private Map<String,Object> page(String sql,List<Object> args,int page,int size,boolean ascending,Long knownTotal){
        SqlPolicy.require(page>=1&&size>=1&&size<=100,"分页范围无效");
        long total=knownTotal!=null ? knownTotal : Objects.requireNonNull(db.queryForObject("SELECT COUNT(*) FROM ("+sql+") counted",Long.class,args.toArray()));
        var values=new ArrayList<>(args);values.add(size);values.add((long)(page-1)*size);
        var items=db.query(sql+" ORDER BY created_at "+(ascending?"ASC":"DESC")+",id "+(ascending?"ASC":"DESC")+" LIMIT ? OFFSET ?",(r,n)->{
            Map<String,Object> item=new LinkedHashMap<>();var metadata=r.getMetaData();
            for(int i=1;i<=metadata.getColumnCount();i++){
                Object value=r.getObject(i);int type=metadata.getColumnType(i);
                if(value!=null&&type==java.sql.Types.TIMESTAMP)value=r.getObject(i,java.time.LocalDateTime.class).toInstant(java.time.ZoneOffset.UTC).toString();
                else if(value!=null&&type==java.sql.Types.DATE)value=r.getObject(i,java.time.LocalDate.class).toString();
                item.put(metadata.getColumnLabel(i),value);
            }return item;
        },values.toArray());
        return Map.of("items",items,"total",total,"page",page,"size",size);
    }
    @GetMapping("/jobs") public Map<String,Object> jobs(@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size,@RequestParam(defaultValue="") String search,@RequestParam(defaultValue="") String target,@RequestParam(defaultValue="") String tag,@RequestParam(defaultValue="") String status,@RequestParam(defaultValue="") String date,@RequestParam(defaultValue="false") boolean eligible,@RequestParam(defaultValue="") String tagId,@RequestParam(defaultValue="desc")String order){
        
        String last="(SELECT o.operation_type FROM operation_request o WHERE o.status='SUCCEEDED' AND o.operation_type IN ('PAUSE','RESUME','DELETE','PUBLISH','ROLLBACK') AND "+"o.platform_job_id"+"=CAST(d.job_id AS CHAR) ORDER BY o.created_at DESC,o.request_id DESC LIMIT 1)";
        String state="CASE WHEN "+last+"='DELETE' THEN 'DELETED' WHEN "+last+"='PAUSE' THEN 'PAUSED' WHEN v.published_at IS NULL THEN 'DRAFT' ELSE COALESCE((SELECT rs.status FROM job_runtime_state rs WHERE rs.native_id=(SELECT bind.doris_job_id FROM doris_job_binding bind JOIN target_activation activation ON activation.binding_id=bind.binding_id WHERE bind.job_id=d.job_id LIMIT 1)),'RUNNING') END";
        String base="SELECT d.job_id AS id,d.job_name AS name,d.description AS description,d.created_at AS created_at,"+j("v.validation_result","definition.target")+" AS target,COALESCE(v.version_no,0) AS version,v.version_id AS version_id,v.published_at AS published_at,v.business_date_column AS date_column,"+j("v.validation_result","definition.schedule")+" AS schedule,(SELECT bind.doris_job_id FROM doris_job_binding bind WHERE bind.version_id=v.version_id LIMIT 1) AS native_id,(SELECT bind.doris_job_name FROM doris_job_binding bind WHERE bind.version_id=v.version_id LIMIT 1) AS native_name,"+state+" AS status FROM job_definition d LEFT JOIN job_version v ON v.version_id=COALESCE((SELECT b.version_id FROM doris_job_binding b JOIN target_activation a ON a.binding_id=b.binding_id WHERE b.job_id=d.job_id LIMIT 1),(SELECT MAX(v2.version_id) FROM job_version v2 WHERE v2.job_id=d.job_id))";
        List<Object> args=new ArrayList<>();String where=" WHERE 1=1";
        if(!search.isBlank()){where+=" AND (LOWER(name) LIKE ? OR LOWER(target) LIKE ? OR CAST(id AS CHAR)=? OR CAST(native_id AS CHAR)=? OR LOWER(native_name) LIKE ?)";args.add("%"+search.toLowerCase()+"%");args.add("%"+search.toLowerCase()+"%");args.add(search);args.add(search);args.add("%"+search.toLowerCase()+"%");}
        if(!target.isBlank()){where+=" AND LOWER(target) LIKE ?";args.add("%"+target.toLowerCase()+"%");}
        if(!tag.isBlank()){where+=" AND EXISTS (SELECT 1 FROM job_tag jt JOIN tag_definition t ON t.tag_id=jt.tag_id WHERE jt.job_id=q.id AND LOWER(t.tag_name) LIKE ?)";args.add("%"+tag.toLowerCase()+"%");}
        if(!tagId.isBlank()){where+=" AND EXISTS (SELECT 1 FROM job_tag jt WHERE jt.job_id=q.id AND jt.tag_id=?)";args.add(tagId);}
        if(eligible)where+=" AND version>0 AND status<>'DELETED'";
        else if(status.isBlank())where+=" AND status<>'DELETED'";else if(!status.equals("ALL")){where+=" AND status=?";args.add(status);}
        if(!date.isBlank()){where+=" AND created_at>=? AND created_at<?";var day=java.time.LocalDate.parse(date);args.add(day.atStartOfDay().minusHours(8));args.add(day.plusDays(1).atStartOfDay().minusHours(8));}
        SqlPolicy.require(Set.of("asc","desc").contains(order),"排序无效");var result=new LinkedHashMap<>(page("SELECT * FROM ("+base+") q"+where,args,page,size,order.equals("asc")));
        var items=(List<Map<String,Object>>)result.get("items");Map<String,List<Tag>> tags=new HashMap<>();
        Map<String,Map<String,String>> pendingActions=new HashMap<>();
        if(!items.isEmpty()){
            var ids=items.stream().map(row->row.get("id").toString()).toList();
            String placeholders=String.join(",",Collections.nCopies(ids.size(),"?"));
            db.query("SELECT jt.job_id,t.tag_id,t.tag_name,t.enabled,t.tag_scope FROM job_tag jt JOIN tag_definition t ON t.tag_id=jt.tag_id WHERE jt.job_id IN ("+placeholders+") ORDER BY t.tag_name",
                (org.springframework.jdbc.core.RowCallbackHandler)r->tags.computeIfAbsent(r.getString(1),k->new ArrayList<>()).add(new Tag(r.getString(2),r.getString(3),r.getBoolean(4),TagScope.valueOf(r.getString(5)))),ids.toArray());
            db.query("SELECT platform_job_id,request_id,operation_type,status FROM operation_request WHERE platform_job_id IN ("+placeholders+") AND status IN ('QUEUED','RUNNING','PENDING_CONFIRMATION') AND operation_type IN ('PAUSE','RESUME','DELETE') ORDER BY request_id DESC",
                (org.springframework.jdbc.core.RowCallbackHandler)r->pendingActions.putIfAbsent(r.getString(1),Map.of("id",r.getString(2),"type",r.getString(3),"status",r.getString(4))),ids.toArray());
        }
        for(var row:items){String id=row.get("id").toString();row.put("id",id);row.put("createdAt",row.get("created_at"));row.put("nativeId",Objects.toString(row.get("native_id"),null));row.put("nativeName",row.get("native_name"));row.put("tags",tags.getOrDefault(id,List.of()));
            row.put("pendingAction",pendingActions.get(id));
            var definition=new LinkedHashMap<String,Object>();definition.put("schedule",row.get("schedule")==null?null:store.object(row.get("schedule").toString()));definition.put("target",row.get("target"));definition.put("dateColumn",row.get("date_column"));var version=new LinkedHashMap<String,Object>();version.put("id",Objects.toString(row.get("version_id"),""));version.put("number",row.get("version"));version.put("publishedAt",row.get("published_at"));version.put("definition",definition);row.put("versions",List.of(version));
        }return result;
    }
    @PostMapping("/reload-jobs") public Map<String,Object> reloadJobs(@RequestBody List<String> ids){
        SqlPolicy.require(ids.size()<=100,"一次最多重载100个任务");var jobs=ids.stream().map(store::jobSummary).filter(job->job.nativeId()!=null).toList();
        var states=new HashMap<String,String>();for(var nativeJob:doris.jobsForIds(jobs.stream().map(Job::nativeId).toList()))states.put(nativeJob.id(),nativeJob.status());
        store.tx(()->{for(var job:jobs){String state=states.getOrDefault(job.nativeId(),"MISSING");if(db.update("UPDATE job_runtime_state SET status=?,checked_at=CURRENT_TIMESTAMP WHERE native_id=?",state,job.nativeId())==0)db.update("INSERT INTO job_runtime_state(native_id,status) VALUES(?,?)",job.nativeId(),state);}return null;});return Map.of("updated",jobs.size());
    }
    @GetMapping("/job-config/{id}") public Job jobConfig(@PathVariable String id){return store.jobSummary(id);}
    @GetMapping("/job/{id}") public Job job(@PathVariable String id){Job job=store.jobSummary(id);
        var versions=job.versions().stream().map(v->{Draft d=v.definition();Draft slim=new Draft(d.jobId(),d.baseVersion(),d.name(),d.target(),d.dateColumn(),d.mode(),"","",d.schedule(),d.tagIds(),"",null);return new Version(v.id(),v.number(),slim,null,v.nativeName(),v.nativeId(),v.publishedAt(),List.<Tag>of());}).toList();
        var remote=job.nativeId()==null?List.<String>of():db.query("SELECT status FROM job_runtime_state WHERE native_id=?",(r,n)->r.getString(1),job.nativeId());
        String state=Set.of("DELETED","DRAFT","PAUSED").contains(job.status())||remote.isEmpty()?job.status():remote.getFirst();
        return new Job(job.id(),job.name(),job.target(),state,job.version(),job.nativeName(),job.nativeId(),job.createdAt(),job.tags(),versions,job.description());
    }
    @GetMapping("/versions/{jobId}") public Map<String,Object> versions(@PathVariable String jobId,@RequestParam(defaultValue="1")int page,@RequestParam(defaultValue="20")int size){
        return page("SELECT version_id AS id,version_no AS version,published_at AS created_at,publish_note AS note FROM job_version WHERE job_id=? AND published_at IS NOT NULL",List.of(jobId),page,size);
    }
    @GetMapping("/version/{id}") public Version version(@PathVariable String id){return store.version(id);}
    @GetMapping("/overview") public Map<String,Object> overview(@RequestParam String date,@RequestParam(defaultValue="1")int page){return page("SELECT snapshot_id AS id,captured_at AS created_at FROM daily_overview_snapshot WHERE business_date=?",List.of(java.time.LocalDate.parse(date)),page,20);}
    @GetMapping("/overview/{id}") public Map<String,Object> overviewMeta(@PathVariable String id){
        var rows=db.queryForList("SELECT snapshot_id AS id,"+j("snapshot_json","date")+" AS date,"+j("snapshot_json","capturedAt")+" AS captured_at,"+j("snapshot_json","totals")+" AS totals,"+j("snapshot_json","warnings")+" AS warnings FROM daily_overview_snapshot WHERE snapshot_id=?",id);
        SqlPolicy.require(!rows.isEmpty(),"快照不存在");var row=rows.getFirst();var out=new LinkedHashMap<String,Object>();out.put("id",id);out.put("date",row.get("date"));out.put("capturedAt",row.get("captured_at"));out.put("totals",store.object(Objects.toString(row.get("totals"),"{}")));try{out.put("warnings",new ObjectMapper().readValue(Objects.toString(row.get("warnings"),"[]"),List.class));}catch(Exception e){out.put("warnings",List.of());}return out;
    }
    @GetMapping("/overview/{id}/jobs") public Map<String,Object> overviewRows(@PathVariable String id,@RequestParam(defaultValue="1")int page,@RequestParam(defaultValue="")String search,@RequestParam(defaultValue="")String status,@RequestParam(defaultValue="")String data){
        store.ensureOverviewDetails(id);
        String sql="SELECT ordinal_no AS id,ordinal_no AS created_at,row_json FROM overview_job_detail WHERE snapshot_id=?";List<Object> args=new ArrayList<>(List.of(id));
        if(!search.isBlank()){sql+=" AND (LOWER(name) LIKE ? OR LOWER(target) LIKE ?)";args.add("%"+search.toLowerCase()+"%");args.add("%"+search.toLowerCase()+"%");}
        if(!status.isBlank()){sql+=" AND status=?";args.add(status);}
        if(!data.isBlank()){sql+=" AND has_data=?";args.add(data);}
        var result=new LinkedHashMap<>(page(sql,args,page,20));result.put("items",((List<Map<String,Object>>)result.get("items")).stream().map(row->store.object(row.get("row_json").toString())).toList());return result;
    }
    @GetMapping("/operation/{id}") public Operation operation(@PathVariable String id){return store.operationWithoutDates(id);}
    @GetMapping("/backfill/{id}/dates") public Map<String,Object> backfillDates(@PathVariable String id,@RequestParam(defaultValue="1")int page,@RequestParam(defaultValue="")String status,@RequestParam(defaultValue="")String date){
        String sql="SELECT CAST(p.biz_date AS CHAR(10)) AS id,p.biz_date AS created_at,p.partition_name,a.label,a.sql_snapshot,a.status,a.attempt_no,a.evidence,a.error_message FROM backfill_partition p JOIN backfill_attempt a ON a.attempt_id=p.current_attempt_id WHERE p.request_id=?";
        List<Object> args=new ArrayList<>(List.of(id));if(!status.isBlank()){sql+=" AND a.status=?";args.add(status);}if(!date.isBlank()){sql+=" AND CAST(p.biz_date AS CHAR(10)) LIKE ?";args.add("%"+date+"%");}
        var result=new LinkedHashMap<>(page(sql,args,page,20));Map<String,Long> counts=new LinkedHashMap<>();db.query("SELECT a.status,COUNT(*) FROM backfill_partition p JOIN backfill_attempt a ON a.attempt_id=p.current_attempt_id WHERE p.request_id=? GROUP BY a.status",(org.springframework.jdbc.core.RowCallbackHandler)r->counts.put(r.getString(1),r.getLong(2)),id);result.put("counts",counts);result.put("items",((List<Map<String,Object>>)result.get("items")).stream().map(row->{if(row.get("evidence")!=null)return store.object(row.get("evidence").toString());Map<String,Object> step=new LinkedHashMap<>();step.put("date",row.get("id"));step.put("partition",row.get("partition_name"));step.put("label",row.get("label"));step.put("sql",row.get("sql_snapshot"));step.put("status",row.get("status"));step.put("attempt",row.get("attempt_no"));step.put("error",row.get("error_message"));return step;}).toList());return result;
    }
    @PostMapping("/reload-tasks") public Map<String,Object> reloadTasks(@RequestBody List<String> ids){
        SqlPolicy.require(ids.size()<=100,"一次最多核对100个任务");for(String id:new LinkedHashSet<>(ids)){Job job=store.jobSummary(id);if(job.nativeId()!=null)store.saveTasks(job,doris.tasksForDay(job.nativeId(),java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))));}return Map.of("updated",ids.size());
    }
    @PostMapping("/refresh-task/{id}") public Map<String,Object> refreshTask(@PathVariable String id){
        String[] parts=id.split("-");SqlPolicy.require(parts.length==3&&parts[1].matches("[0-9]+")&&parts[2].matches("[0-9]+"),"Task ID 无效");
        var owners=db.query("SELECT job_id FROM doris_job_binding WHERE cluster_id='default' AND doris_job_id=?",(r,n)->r.getString(1),parts[1]);SqlPolicy.require(!owners.isEmpty(),"Task 不属于平台任务");Job job=store.jobSummary(owners.getFirst());store.saveTasks(job,doris.tasks(parts[1]));return task(id);
    }
    @GetMapping("/task/{id}") public Map<String,Object> task(@PathVariable String id){
        String[] parts=id.split("-");SqlPolicy.require(parts.length==3&&parts[0].equals("task")&&parts[1].matches("[0-9]+")&&parts[2].matches("[0-9]+"),"Task ID 无效");
        var rows=db.query("SELECT native_fields FROM doris_task_snapshot WHERE cluster_id='default' AND doris_job_id=? AND doris_task_id=?",(r,n)->store.object(r.getString(1)),parts[1],parts[2]);SqlPolicy.require(!rows.isEmpty(),"Task 不存在");return rows.getFirst();
    }
    @GetMapping("/records") public Map<String,Object> records(@RequestParam(defaultValue="1")int page,@RequestParam(defaultValue="20")int size,@RequestParam String section,@RequestParam(defaultValue="")String search,@RequestParam(defaultValue="")String job,@RequestParam(defaultValue="")String status,@RequestParam(defaultValue="")String type,@RequestParam(defaultValue="")String start,@RequestParam(defaultValue="")String end,@RequestParam(defaultValue="")String tag){
        String types=switch(section){case "releases"->"'PUBLISH','ROLLBACK'";case "backfillRuns"->"'BACKFILL'";case "audit"->"'PAUSE','RESUME','DELETE','TAG_UPDATE','DESCRIPTION_UPDATE'";case "runs"->"'MANUAL_RUN','TASK_RETRY'";default->throw new IllegalArgumentException("记录类型无效");};
        String sql="SELECT CAST(request_id AS CHAR) AS id,operation_type AS type,"+j("request_payload","jobId")+" AS job_id,"+j("request_payload","name")+" AS name,target_table AS target,"+j("request_payload","version")+" AS version,status,created_at,error_message AS error,"+j("request_payload","publishNote")+" AS note,"+j("request_payload","tags")+" AS tags FROM operation_request WHERE operation_type IN ("+types+")";
        // Filter both sources before the UNION. Some imported tasks only have a sync timestamp.
        var times = new ArrayList<Object>();
        String range = "";
        if (!start.isBlank()) {
            range += " AND created_at>=?";
            times.add(java.time.LocalDateTime.parse(start).minusHours(8));
        }
        if (!end.isBlank()) {
            range += " AND created_at<?";
            times.add(java.time.LocalDateTime.parse(end).plusMinutes(1).minusHours(8));
        }
        sql += range;
        String tasks = "";
        List<Object> args = new ArrayList<>(times);
        if(section.equals("runs")) {
            tasks = " WHERE 1=1";
            if (!range.isEmpty()) {
                tasks += " AND ((1=1" + range.replace("created_at","t.native_created_at")
                        + ") OR (t.native_created_at IS NULL" + range.replace("created_at","t.synced_at") + "))";
                args.addAll(times);
                args.addAll(times);
            }
            sql+=" UNION ALL SELECT CONCAT('task-',CAST(t.doris_job_id AS CHAR),'-',CAST(t.doris_task_id AS CHAR)) AS id,'TASK' AS type,CAST(b.job_id AS CHAR) AS job_id,d.job_name AS name,t.target_table AS target,CAST(v.version_no AS CHAR) AS version,CASE WHEN t.native_status='SUCCESS' THEN 'SUCCEEDED' ELSE t.native_status END AS status,COALESCE(t.native_created_at,t.synced_at) AS created_at,t.error_message AS error,NULL AS note,v.tags_snapshot AS tags FROM doris_task_snapshot t LEFT JOIN doris_job_binding b ON b.cluster_id=t.cluster_id AND b.doris_job_id=t.doris_job_id LEFT JOIN job_definition d ON d.job_id=b.job_id LEFT JOIN job_version v ON v.version_id=b.version_id" + tasks;
        }
        Long total = null;
        if (search.isBlank() && job.isBlank() && status.isBlank() && type.isBlank() && tag.isBlank()) {
            total = ListPage.count(db,"FROM operation_request WHERE operation_type IN ("+types+")" + range,times);
            if (!tasks.isEmpty()) total += ListPage.count(db,"FROM doris_task_snapshot t" + tasks,args.subList(times.size(),args.size()));
        }
        String where=" WHERE 1=1";
        if(!search.isBlank()){where+=" AND (LOWER(name) LIKE ? OR LOWER(target) LIKE ? OR LOWER(note) LIKE ?)";for(int i=0;i<3;i++)args.add("%"+search.toLowerCase()+"%");}
        if(!job.isBlank()){where+=" AND job_id=?";args.add(job);}
        if(!status.isBlank()){where+=" AND status=?";args.add(status);}
        if(!type.isBlank()){where+=" AND type=?";args.add(type);}
        if(!tag.isBlank()){where+=" AND LOWER(tags) LIKE ?";args.add("%"+tag.toLowerCase()+"%");}
        return page("SELECT * FROM ("+sql+") q"+where,args,page,size,false,total);
    }
}
