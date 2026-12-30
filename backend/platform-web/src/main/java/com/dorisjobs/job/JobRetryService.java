package com.dorisjobs.job;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.JdbcDorisGateway;
import com.dorisjobs.PlatformConfig;
import com.dorisjobs.PlatformStore;
import com.dorisjobs.sql.SqlPolicy;

import static com.dorisjobs.model.Models.*;
import static com.dorisjobs.sql.SqlPolicy.*;
import java.math.BigInteger;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/** Retries only failed native scheduled Tasks. Backfills and SELECT queries are excluded. */
@Service
public class JobRetryService {
    private static final Logger log=LoggerFactory.getLogger(JobRetryService.class);
    private static final String ACTOR="system-job-retry";
    private static final Set<String> ACTIVE=Set.of("RUNNING","PENDING","QUEUED");
    private static final Pattern RELATIVE_TIME=Pattern.compile("(?i)\\b(CURRENT_DATE|CURRENT_TIMESTAMP|CURDATE|CURTIME|NOW|LOCALTIME|LOCALTIMESTAMP)\\b");
    private final PlatformStore store;
    private final DorisGateway doris;
    private final PlatformConfig platform;
    private final JobRetryConfig config;
    private final Clock clock;
    private final Object stateLock=new Object();
    private final ReentrantLock scanLock=new ReentrantLock();
    private volatile boolean ready;
    // Guarded by scanLock; hydrate once after startup, then track only unfinished records.
    private final Set<String> trackedRetries=new HashSet<>();
    private boolean trackedLoaded;

    /** 注入所需依赖，初始化本组件使用的执行资源和配置。 */
    @Autowired public JobRetryService(PlatformStore store,DorisGateway doris,PlatformConfig platform,JobRetryConfig config){
        this(store,doris,platform,config,Clock.systemUTC());
    }
    JobRetryService(PlatformStore store,DorisGateway doris,PlatformConfig platform,JobRetryConfig config,Clock clock){
        this.store=store;this.doris=doris;this.platform=platform;this.config=config;this.clock=clock;
    }
    /** 启动后初始化自动重跑跟踪，恢复平台保存的未完成请求。 */
    @EventListener(ApplicationReadyEvent.class) public void ready(){ready=true;}
    /** 按配置周期扫描原生 Job 失败任务，发现需要重跑的执行。 */
    @Scheduled(fixedDelayString="${platform.job-retry.poll-interval-seconds:1800}",initialDelay=5,timeUnit=TimeUnit.SECONDS)
    public void scheduledScan(){if(ready)scan();}
    /** 定期推进已经登记的重跑请求，独立于失败任务扫描周期。 */
    @Scheduled(fixedDelay=30,initialDelay=5,timeUnit=TimeUnit.SECONDS)
    public void scheduledRetryProgress(){if(ready)progressRetries();}

    /** 在启用策略时推进重跑状态，避免重复并发处理。 */
    public void progressRetries(){
        if(platform.demo()||!scanLock.tryLock())return;
        try{processTrackedRetries();}
        catch(Exception e){log.warn("已发现重跑记录更新失败: {}",JdbcDorisGateway.redact(e.getMessage()));}
        finally{scanLock.unlock();}
    }
    /** 加载并遍历需要跟踪的重跑请求，完成后移出跟踪集合。 */
    private void processTrackedRetries(){
        if(!trackedLoaded){
            for(Operation op:store.jobRetryOperations())if(needsTracking(op))trackedRetries.add(op.id());
            trackedLoaded=true;
        }
        for(String id:List.copyOf(trackedRetries)){
            try{process(id);restoreSchedule(id);if(!needsTracking(store.operation(id)))trackedRetries.remove(id);}
            catch(Exception e){warning(id,e);}
        }
    }
    /** 判断请求是否仍需执行、结果核对或调度恢复。 */
    private boolean needsTracking(Operation op){return Set.of("QUEUED","RUNNING").contains(op.status())||Boolean.TRUE.equals(op.payload().get("sourcePaused"));}

    /** 读取当日 Task 并为符合条件的失败任务登记去重后的自动重跑请求。 */
    public void scan(){
        if(platform.demo()||!scanLock.tryLock())return;
        try{
            // Known retries have a separate short timer; this does not rediscover native Jobs.
            processTrackedRetries();
            if(!config.enabled()||config.maxAttempts()==0)return;
            Map<String,DorisGateway.NativeJob> remote=new HashMap<>();
            for(var job:doris.jobs())remote.put(job.id(),job);
            for(Job job:store.currentJobs()){
                if(job.nativeId()==null||"DELETED".equals(job.status()))continue;
                Version version=job.versions().stream().filter(v->v.number()==job.version()).findFirst().orElse(null);
                if(version==null||version.definition().schedule()==null||!Set.of("AT","EVERY").contains(version.definition().schedule().type()))continue;
                var nativeJob=remote.get(job.nativeId());
                if(nativeJob==null||!nativeJob.name().equals(job.nativeName())||!Set.of("RUNNING","FINISHED").contains(nativeJob.status()))continue;
                try{
                    List<Map<String,Object>> tasks=doris.tasksForDay(nativeJob.id(),LocalDate.now(clock.withZone(ZoneId.of("Asia/Shanghai"))));store.saveTasks(job,tasks);
                    Map<String,Object> task=latest(tasks,nativeJob.id());
                    if(task==null||!"FAILED".equals(field(task,"Status")))continue;
                    String key="task_retry_"+nativeJob.id()+"_"+field(task,"TaskId");
                    if(store.byKey(key,ACTOR).isPresent())continue;
                    Map<String,Object> payload=new LinkedHashMap<>();
                    payload.put("jobId",job.id());payload.put("name",job.name());payload.put("target",job.target());payload.put("version",version.number());payload.put("tags",version.tags());
                    payload.put("sourceVersionId",version.id());payload.put("sourceNativeId",nativeJob.id());payload.put("sourceNativeName",nativeJob.name());
                    payload.put("sourceTaskId",field(task,"TaskId"));payload.put("sourceTask",task);payload.put("sqlBody",sqlBody(version));
                    payload.put("maxAttempts",config.maxAttempts());payload.put("delaySeconds",config.delaySeconds());
                    payload.put("nextRetryAt",clock.instant().plusSeconds(config.delaySeconds()).toString());payload.put("attempts",List.of());
                    // begin also prevents a retry from conflicting with publishing, management or backfill.
                    Operation created=store.begin(key,ACTOR,"TASK_RETRY",payload);
                    trackedRetries.add(created.id());
                    process(created.id());restoreSchedule(created.id());
                }catch(IllegalArgumentException e){log.debug("定时 Job {} 暂不重跑: {}",job.id(),e.getMessage());}
                catch(Exception e){log.warn("定时 Job {} 检查失败: {}",job.id(),JdbcDorisGateway.redact(e.getMessage()));}
            }
        }catch(Exception e){log.warn("定时 Job 自动重跑检查失败: {}",JdbcDorisGateway.redact(e.getMessage()));}
        finally{scanLock.unlock();}
    }
    /** 核对指定重跑操作的最新状态并返回持久化结果。 */
    public Operation refresh(String id){
        if(!scanLock.tryLock())return store.operation(id);
        try{process(id);restoreSchedule(id);}catch(Exception e){warning(id,e);}finally{scanLock.unlock();}
        return store.operation(id);
    }
    /** 请求停止后续自动重跑；已下发的任务继续跟踪结果。 */
    public Operation stop(String id){
        synchronized(stateLock){Operation op=store.operation(id);require("TASK_RETRY".equals(op.type()),"不是定时 Job 重跑记录");
            if(Boolean.TRUE.equals(op.payload().get("stopRequested")))return op;
            require(Set.of("QUEUED","RUNNING").contains(op.status()),"自动重跑已结束");
            op.payload().put("stopRequested",true);
            boolean inFlight=attempts(op).stream().anyMatch(a->"RUNNING".equals(a.status()));
            store.updateOperation(id,inFlight?"RUNNING":"STOPPED",inFlight?null:"用户停止自动重跑",op.payload());return store.operation(id);
        }
    }
    /** 推进单个重跑请求，处理调度协调、次数限制、延迟及执行结果。 */
    private void process(String id){
        Operation op=store.operation(id);require("TASK_RETRY".equals(op.type()),"不是定时 Job 重跑记录");
        if(!Set.of("QUEUED","RUNNING").contains(op.status())){restoreSchedule(id);return;}
        List<JobRetryAttempt> history=attempts(op);
        if(!config.enabled()||config.maxAttempts()==0)stop(id);
        if(!history.isEmpty()&&"RUNNING".equals(history.getLast().status())){pollAttempt(id);return;}
        op=store.operation(id);
        if(Boolean.TRUE.equals(op.payload().get("stopRequested"))){finish(id,"STOPPED","已停止自动重跑");return;}
        Job job=store.jobSummary(op.jobId());
        if("DELETED".equals(job.status())||job.version()!=op.version()||!Objects.equals(job.nativeId(),op.payload().get("sourceNativeId"))){finish(id,"STOPPED","任务已删除或版本已变化，未重跑旧版本");return;}
        DorisGateway.NativeJob source=find(doris.jobs(),op.payload().get("sourceNativeId").toString(),op.payload().get("sourceNativeName").toString());
        if(source==null){finish(id,"STOPPED","原定时 Job 已不存在");return;}
        boolean ownsPause=Boolean.TRUE.equals(op.payload().get("sourcePaused"));
        if(!Set.of("RUNNING","FINISHED").contains(source.status())&&!(ownsPause&&"PAUSED".equals(source.status()))){finish(id,"STOPPED","原定时 Job 已暂停或结束，未自动重跑");return;}
        List<Map<String,Object>> sourceTasks=doris.tasks(source.id());
        Map<String,Object> latest=latest(sourceTasks,source.id());
        if(sourceTasks.stream().anyMatch(t->ACTIVE.contains(field(t,"Status"))))return;
        if(latest==null||!Objects.equals(field(latest,"TaskId"),op.payload().get("sourceTaskId"))||!"FAILED".equals(field(latest,"Status"))){finish(id,"STOPPED","原 Job 已有更新的执行结果，未重复补跑旧 Task");return;}
        if(crossesDate(op)){finish(id,"STOPPED","含相对时间的 SQL 已跨业务日，请手动回填，避免计算到其他日期");return;}
        if("RUNNING".equals(source.status())){
            synchronized(stateLock){Operation current=store.operation(id);if(stopped(current)){finish(id,"STOPPED","用户停止自动重跑");return;}
                current.payload().put("sourcePaused",true);store.updateOperation(id,"QUEUED",null,current.payload());}
            doris.action(source,"PAUSE");
            // PAUSE can race with a normal schedule tick. Never replay over a newer task.
            sourceTasks=doris.tasks(source.id());latest=latest(sourceTasks,source.id());
            if(sourceTasks.stream().anyMatch(t->ACTIVE.contains(field(t,"Status")))||latest==null||!field(latest,"TaskId").equals(op.payload().get("sourceTaskId"))){finish(id,"STOPPED","暂停时原 Job 产生了新的 Task，未下发重跑");return;}
        }
        // Keep the original schedule paused throughout the one-minute retry delay.
        if(clock.instant().isBefore(Instant.parse(op.payload().get("nextRetryAt").toString())))return;
        JobRetryAttempt attempt;
        synchronized(stateLock){
            Operation current=store.operation(id);
            if(stopped(current)){finish(id,"STOPPED","用户停止自动重跑");return;}
            List<JobRetryAttempt> all=attempts(current);int number=all.size()+1;
            if(number>limit(current)){finish(id,"FAILED","已达到自动重跑次数上限");return;}
            String name="platform_retry_"+id+"_"+number;
            String ddl="CREATE JOB "+name+" ON SCHEDULE AT CURRENT_TIMESTAMP DO "+current.payload().get("sqlBody")+";";
            attempt=new JobRetryAttempt(number,name,null,ddl,"RUNNING",null,clock.instant().toString(),null,Map.of());
            all.add(attempt);current.payload().put("attempts",all);current.payload().put("nextStatusCheckAt",clock.instant().plusSeconds(300).toString());current.payload().remove("refreshError");
            // This durable intent is written before CREATE. Recovery only looks up this name.
            store.updateOperation(id,"RUNNING",null,current.payload());
        }
        // A stop acknowledges all later attempts; this attempt has already been committed in flight.
        try{
            var created=doris.create(attempt.name(),attempt.ddl(),op.target());
            synchronized(stateLock){Operation current=store.operation(id);List<JobRetryAttempt> all=attempts(current);JobRetryAttempt a=all.getLast();
                all.set(all.size()-1,new JobRetryAttempt(a.number(),a.name(),created.id(),a.ddl(),a.status(),a.error(),a.createdAt(),a.finishedAt(),a.nativeFields()));
                current.payload().put("attempts",all);store.updateOperation(id,"RUNNING",null,current.payload());}
        }catch(Exception e){
            if(e instanceof JdbcDorisGateway.RemoteError remote&&!remote.uncertain()){
                synchronized(stateLock){Operation current=store.operation(id);List<JobRetryAttempt> all=attempts(current);var a=all.getLast();
                    String error=JdbcDorisGateway.redact(e.getMessage());
                    all.set(all.size()-1,new JobRetryAttempt(a.number(),a.name(),null,a.ddl(),"FAILED",error,a.createdAt(),clock.instant().toString(),Map.of("errorCode",remote.code,"sqlState",Objects.toString(remote.sqlState,""))));
                    current.payload().put("attempts",all);current.payload().remove("nextStatusCheckAt");current.payload().remove("refreshError");
                    if(stopped(current))store.updateOperation(id,"STOPPED",error,current.payload());
                    else if(all.size()>=limit(current))store.updateOperation(id,"FAILED",error,current.payload());
                    else{current.payload().put("nextRetryAt",clock.instant().plusSeconds(delay(current)).toString());store.updateOperation(id,"QUEUED",error,current.payload());}
                }
                restoreSchedule(id);
            }else warning(id,e);
        }
    }
    /** 读取当前重跑尝试的远端状态，保留结果不明确时的跟踪。 */
    private void pollAttempt(String id){
        Operation op=store.operation(id);JobRetryAttempt last=attempts(op).getLast();
        Instant due=op.payload().get("nextStatusCheckAt") instanceof String value?Instant.parse(value):Instant.parse(last.createdAt()).plusSeconds(300);
        if(clock.instant().isBefore(due))return;
        synchronized(stateLock){op=store.operation(id);op.payload().put("nextStatusCheckAt",clock.instant().plusSeconds(300).toString());store.updateOperation(id,op.status(),op.error(),op.payload());}

        String nativeId=last.nativeId();
        if(nativeId==null){
            var found=doris.jobs().stream().filter(j->j.name().equals(last.name())).findFirst();
            if(found.isEmpty()){warning(id,new IllegalStateException("暂未查到已提交的重跑 Job；仅查询该名称，不重复下发"));return;}
            nativeId=found.get().id();
        }
        List<Map<String,Object>> tasks=doris.tasks(nativeId);Map<String,Object> task=latest(tasks,nativeId);
        String state=task==null?"RUNNING":field(task,"Status");
        if(ACTIVE.contains(state)){
            synchronized(stateLock){Operation current=store.operation(id);List<JobRetryAttempt> all=attempts(current);JobRetryAttempt a=all.getLast();
                all.set(all.size()-1,new JobRetryAttempt(a.number(),a.name(),nativeId,a.ddl(),"RUNNING",null,a.createdAt(),null,task==null?Map.of():task));
                current.payload().put("attempts",all);current.payload().remove("refreshError");store.updateOperation(id,"RUNNING",null,current.payload());}
            return;
        }
        if(!Set.of("SUCCESS","SUCCEEDED","FAILED","CANCELED","CANCELLED").contains(state))return;
        synchronized(stateLock){
            Operation current=store.operation(id);List<JobRetryAttempt> all=attempts(current);JobRetryAttempt a=all.getLast();
            boolean success=Set.of("SUCCESS","SUCCEEDED").contains(state);
            boolean cancelled=Set.of("CANCELED","CANCELLED").contains(state);
            String error=success?null:field(task,"ErrorMsg");
            all.set(all.size()-1,new JobRetryAttempt(a.number(),a.name(),nativeId,a.ddl(),success?"SUCCEEDED":cancelled?"STOPPED":"FAILED",error,a.createdAt(),clock.instant().toString(),task));
            current.payload().put("attempts",all);current.payload().remove("refreshError");current.payload().remove("nextStatusCheckAt");
            if(success)store.updateOperation(id,"SUCCEEDED",null,current.payload());
            else if(stopped(current)||cancelled)store.updateOperation(id,"STOPPED",error,current.payload());
            else if(all.size()>=limit(current))store.updateOperation(id,"FAILED","自动重跑次数已用完："+error,current.payload());
            else{current.payload().put("nextRetryAt",clock.instant().plusSeconds(delay(current)).toString());store.updateOperation(id,"QUEUED",error,current.payload());}
        }
        restoreSchedule(id);
    }
    /** 汇总重跑的终态并保存执行证据。 */
    private void finish(String id,String status,String error){
        synchronized(stateLock){Operation op=store.operation(id);store.updateOperation(id,status,error,op.payload());}
    }
    /** 恢复平台本次暂停的原调度，恢复失败时保留提示。 */
    private void restoreSchedule(String id){
        Operation op=store.operation(id);
        if(Set.of("QUEUED","RUNNING").contains(op.status())||!Boolean.TRUE.equals(op.payload().get("sourcePaused")))return;
        try{
            var source=find(doris.jobs(),op.payload().get("sourceNativeId").toString(),op.payload().get("sourceNativeName").toString());
            if(source!=null&&"PAUSED".equals(source.status()))doris.action(source,"RESUME");
            synchronized(stateLock){Operation current=store.operation(id);current.payload().put("sourcePaused",false);current.payload().remove("resumeError");store.updateOperation(id,current.status(),current.error(),current.payload());}
        }catch(Exception e){synchronized(stateLock){Operation current=store.operation(id);current.payload().put("resumeError",JdbcDorisGateway.redact(e.getMessage()));store.updateOperation(id,current.status(),current.error(),current.payload());}}
    }
    /** 把进度核对或恢复中的错误记录到请求，供页面展示。 */
    private void warning(String id,Exception e){
        synchronized(stateLock){Operation op=store.operation(id);op.payload().put("refreshError",JdbcDorisGateway.redact(e.getMessage()));store.updateOperation(id,op.status(),op.error(),op.payload());}
    }
    /** 从载荷恢复重跑尝试列表，便于追加和更新记录。 */
    private List<JobRetryAttempt> attempts(Operation op){Object raw=op.payload().get("attempts");if(!(raw instanceof List<?> list))return new ArrayList<>();return new ArrayList<>(list.stream().map(a->store.convert(a,JobRetryAttempt.class)).toList());}
    /** 检查是否已要求停止后续自动重跑。 */
    private boolean stopped(Operation op){return Boolean.TRUE.equals(op.payload().get("stopRequested"));}
    /** 读取请求保存的最大尝试次数，保持历史请求策略一致。 */
    private int limit(Operation op){return ((Number)op.payload().get("maxAttempts")).intValue();}
    /** 读取请求保存的重跑延迟，计算下一次允许提交时间。 */
    private int delay(Operation op){return ((Number)op.payload().get("delaySeconds")).intValue();}
    /** 从已发布版本提取可重跑的业务 INSERT 内容。 */
    private String sqlBody(Version version){String ddl=version.ddl();int offset=ddl.indexOf("\nDO INSERT INTO ");require(offset>=0,"版本未保存可重跑的 INSERT SQL");return ddl.substring(offset+4).replaceFirst(";\\s*$","");}
    /** 判断源 Task 与当前业务日是否跨日，防止相对日期 SQL 重跑错日期。 */
    private boolean crossesDate(Operation op){
        if(!RELATIVE_TIME.matcher(new SqlPolicy().masked(op.payload().get("sqlBody").toString())).find())return false;
        Map<String,Object> task=store.object(store.json(op.payload().get("sourceTask")));
        try{
            String value=field(task,"CreateTime").replace(' ','T');ZoneId zone=ZoneId.of("Asia/Shanghai");
            LocalDate taskDay=value.matches(".*(?:Z|[+-]\\d{2}:\\d{2})$")
                ?OffsetDateTime.parse(value).atZoneSameInstant(zone).toLocalDate():LocalDateTime.parse(value).toLocalDate();
            return !taskDay.equals(LocalDate.now(clock.withZone(zone)));
        }
        catch(Exception e){return true;}
    }
    /** 读取重跑载荷中的字段并处理缺省值。 */
    private static String field(Map<String,Object> row,String key){return JdbcDorisGateway.field(row,key);}
    /** 定位当前请求的最近一次重跑尝试。 */
    private static Map<String,Object> latest(List<Map<String,Object>> tasks,String nativeId){
        return tasks.stream().filter(t->nativeId.equals(field(t,"JobId"))&&field(t,"TaskId").matches("[0-9]+"))
                .max(Comparator.comparing(t->new BigInteger(field(t,"TaskId")))).orElse(null);
    }
    /** 同时匹配 ID 和名称查找远端 Job；未找到时返回空值。 */
    private static DorisGateway.NativeJob find(List<DorisGateway.NativeJob> jobs,String id,String name){return jobs.stream().filter(j->j.id().equals(id)&&j.name().equals(name)).findFirst().orElse(null);}
}
