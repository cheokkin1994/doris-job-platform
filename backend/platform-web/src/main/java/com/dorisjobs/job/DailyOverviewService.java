package com.dorisjobs.job;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.JdbcDorisGateway;
import com.dorisjobs.PlatformConfig;
import com.dorisjobs.PlatformStore;

import static com.dorisjobs.model.Models.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class DailyOverviewService {
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    private final PlatformStore store;
    private final DorisGateway doris;
    private final PlatformConfig config;
    /** 注入所需依赖，初始化本组件使用的执行资源和配置。 */
    public DailyOverviewService(PlatformStore store,DorisGateway doris,PlatformConfig config){this.store=store;this.doris=doris;this.config=config;}
    /** 定期采集上海业务日概览，保存成功状态与目标表数据的独立统计。 */
    @Scheduled(fixedDelay=3600,initialDelay=60,timeUnit=TimeUnit.SECONDS)
    public void scheduledCapture(){try{capture();}catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("今日概览采集失败：{}",JdbcDorisGateway.redact(e.getMessage()));}}
    /** 解析运行记录时间，供业务日筛选和最近运行时间比较。 */
    private Instant instant(String value){
        if(value==null||value.isBlank())return null;
        try{return OffsetDateTime.parse(value.replace(' ','T')).toInstant();}catch(Exception e){
            try{return LocalDateTime.parse(value.replace(' ','T')).atZone(ZONE).toInstant();}catch(Exception ignored){return null;}
        }
    }
    /** 判断某个绝对时间是否落在指定上海业务日。 */
    private boolean today(Instant at,LocalDate day){return at!=null&&at.atZone(ZONE).toLocalDate().equals(day);}
    /** 测试库和显式 _test 表不参与正式目标表产出统计。 */
    private boolean testTarget(String target){
        String[] parts=target.replace("`","").toLowerCase(Locale.ROOT).split("\\.");
        String suffix=Objects.toString(config.doris().testDatabaseSuffix(),"").toLowerCase(Locale.ROOT);
        return parts.length==2&&(parts[0].endsWith("_test")||parts[1].endsWith("_test")||(!suffix.isBlank()&&parts[0].endsWith(suffix)));
    }
    /** 同步任务快照、按 Job 去重成功记录并检查目标表今日分区，保存本次统计快照。 */
    public synchronized Map<String,Object> capture(){
        LocalDate day=LocalDate.now(ZONE);List<String> warnings=new ArrayList<>();
        List<Job> all=store.overviewJobs().stream().filter(j->!"DELETED".equals(j.status())).toList();
        List<Job> jobs=all.stream().filter(j->j.version()>0).toList();
        Map<String,String> nativeOwners=new HashMap<>();
        for(Job job:jobs)for(Version v:job.versions())if(v.nativeId()!=null&&v.publishedAt()!=null)nativeOwners.put(v.nativeId(),job.id());
        for(Job job:jobs)if(job.nativeId()!=null)try{store.saveTasks(job,doris.tasks(job.nativeId()));}catch(Exception e){warnings.add(job.name()+"：任务读取失败，使用已保存记录。"+JdbcDorisGateway.redact(e.getMessage()));}
        List<Map<String,Object>> tasks=store.taskSnapshotsForDay(day);
        try{tasks=doris.normalizeTaskTimes(tasks);}catch(Exception e){warnings.add("任务时区读取失败："+JdbcDorisGateway.redact(e.getMessage()));}
        Set<String> succeeded=new HashSet<>();Map<String,Instant> latest=new HashMap<>();Map<String,String> statuses=new HashMap<>();
        for(var task:tasks){
            String owner=nativeOwners.get(JdbcDorisGateway.field(task,"JobId"));if(owner==null)continue;
            Instant end=instant(JdbcDorisGateway.field(task,"FinishTime")),start=instant(JdbcDorisGateway.field(task,"CreateTime"));
            Instant at=end!=null?end:start;if(!today(at,day))continue;
            String status=JdbcDorisGateway.field(task,"Status");if(Set.of("SUCCESS","SUCCEEDED").contains(status))succeeded.add(owner);
            if(at!=null&&(latest.get(owner)==null||at.isAfter(latest.get(owner)))){latest.put(owner,at);statuses.put(owner,status);}
        }
        Map<String,Job> currentJobs=new HashMap<>();for(Job job:jobs)currentJobs.put(job.id(),job);
        for(Operation op:store.overviewOperations(day))if(Set.of("MANUAL_RUN","TASK_RETRY","BACKFILL").contains(op.type())){
            if("BACKFILL".equals(op.type())){
                Job owner=currentJobs.get(op.jobId());Object definition=op.payload().get("backfill");
                if(owner==null||!owner.target().equals(op.target())||!(definition instanceof Map<?,?> backfill)
                    ||!"PROD".equals(backfill.get("environment"))||Boolean.TRUE.equals(op.payload().get("example"))
                    ||Boolean.TRUE.equals(op.payload().get("demoRetryExample")))continue;
            }
            Instant at=instant(op.finishedAt()!=null?op.finishedAt():op.createdAt());if(!today(at,day))continue;
            if("SUCCEEDED".equals(op.status()))succeeded.add(op.jobId());
            if(latest.get(op.jobId())==null||at.isAfter(latest.get(op.jobId()))){latest.put(op.jobId(),at);statuses.put(op.jobId(),op.status());}
        }
        Map<String,DorisGateway.TableOutput> outputs=new LinkedHashMap<>();
        for(Job job:jobs)if(!testTarget(job.target())&&!outputs.containsKey(job.target())){
            Version version=job.versions().stream().filter(v->v.number()==job.version()).findFirst().orElseThrow();
            try{outputs.put(job.target(),doris.tableOutput(job.target(),version.definition().dateColumn(),day));}
            catch(Exception e){outputs.put(job.target(),new DorisGateway.TableOutput(job.target(),null,null,null,JdbcDorisGateway.redact(e.getMessage())));}
        }
        List<Map<String,Object>> details=new ArrayList<>();int success=0;
        for(Job job:jobs){
            boolean excluded=testTarget(job.target());
            var table=outputs.getOrDefault(job.target(),new DorisGateway.TableOutput(job.target(),null,null,null,null));boolean ok=succeeded.contains(job.id());
            if(ok)success++;
            Map<String,Object> row=new LinkedHashMap<>();row.put("jobId",job.id());row.put("name",job.name());row.put("target",job.target());row.put("version",job.version());row.put("tags",job.tags());
            row.put("dataExcluded",excluded);row.put("successToday",ok);row.put("hasTodayData",table.hasTodayData());row.put("todayPartition",table.todayPartition());row.put("latestPartition",table.latestPartition());row.put("error",table.error());
            row.put("latestStatus",statuses.getOrDefault(job.id(),"NOT_RUN"));row.put("lastRunAt",latest.get(job.id())==null?null:latest.get(job.id()).toString());details.add(row);
        }
        Map<String,Object> totals=new LinkedHashMap<>();totals.put("totalJobs",all.size());totals.put("publishedJobs",jobs.size());totals.put("draftJobs",all.size()-jobs.size());totals.put("successJobs",success);
        totals.put("targetTables",outputs.size());totals.put("tablesWithTodayData",outputs.values().stream().filter(t->Boolean.TRUE.equals(t.hasTodayData())).count());totals.put("unknownTables",outputs.values().stream().filter(t->t.hasTodayData()==null).count());
        Map<String,Object> snapshot=new LinkedHashMap<>();snapshot.put("date",day.toString());snapshot.put("capturedAt",Instant.now().toString());snapshot.put("timezone","Asia/Shanghai");snapshot.put("totals",totals);snapshot.put("jobs",details);snapshot.put("tables",new ArrayList<>(outputs.values()));snapshot.put("warnings",warnings);
        return store.saveOverview(snapshot);
    }
    /** 按业务日期返回已保存快照，不重新计算历史业务数据。 */
    public Map<String,Object> history(LocalDate day){return Map.of("date",day.toString(),"snapshots",store.overviewHistory(day));}
}
