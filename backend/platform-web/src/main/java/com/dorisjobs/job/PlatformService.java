package com.dorisjobs.job;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.JdbcDorisGateway;
import com.dorisjobs.PlatformConfig;
import com.dorisjobs.PlatformStore;
import com.dorisjobs.sql.SqlPolicy;

import static com.dorisjobs.model.Models.*;
import static com.dorisjobs.sql.SqlPolicy.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import jakarta.annotation.PreDestroy;

@Service
public class PlatformService {
    public static final String SAMPLE_SQL="SELECT biz_date, business_code, COUNT(*) AS event_count,\n       CAST(SUM(amount) AS DECIMAL(28, 2)) AS amount\nFROM ods.business_events\nWHERE biz_date = DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)\nGROUP BY biz_date, business_code";
    private final PlatformStore store;
    private final DorisGateway doris;
    private final QueryService queries;
    private final SqlPolicy policy;
    private final PlatformConfig config;
    private final ExecutorService worker=new ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(128));
    private final Set<String> scheduled=ConcurrentHashMap.newKeySet();
    // State transitions are short and serialized; never hold this lock during Doris calls.
    private final Object backfillLock=new Object();
    private final Set<String> activeBackfills=ConcurrentHashMap.newKeySet();
    private final Set<String> refreshingBackfills=ConcurrentHashMap.newKeySet();
    private final Set<String> resumingBackfills=ConcurrentHashMap.newKeySet();
    private final Map<String,PreviewEntry> previews=new ConcurrentHashMap<>();
    private record PreviewEntry(BackfillPreview preview,Instant at){}
    /** 注入所需依赖，初始化本组件使用的执行资源和配置。 */
    public PlatformService(PlatformStore store,DorisGateway doris,QueryService queries,SqlPolicy policy,PlatformConfig config){this.store=store;this.doris=doris;this.queries=queries;this.policy=policy;this.config=config;}
    /** 服务启动后恢复未完成操作；demo 模式同时准备演示任务和记录。 */
    @EventListener(ApplicationReadyEvent.class) public void ready(){
        store.recoverInterrupted();
        recoverBackfills();
        if(config.demo()&&store.jobs().isEmpty()){
            Tag tag=store.saveTag(null,"日汇总",true);
            Draft draft=new Draft(null,0,"每日汇总任务","dws.daily_summary","biz_date","TEMPLATE",SAMPLE_SQL,"",new Schedule("EVERY",1,"DAY",null,null,null),List.of(tag.id()),"本地演示初始版本",null);
            Validation v=validate(draft,"demo");Version version=store.version(v.versionId());
            var nativeJob=doris.create(version.nativeName(),version.ddl(),version.definition().target());
            version=store.activate(version,nativeJob,List.of(tag),draft.publishNote());
            Map<String,Object> payload=base(store.jobSummary(v.jobId()),version.number());payload.put("ddl",version.ddl());payload.put("publishNote",draft.publishNote());payload.put("example",true);
            Operation op=store.begin("seed-publish-001","demo","PUBLISH",payload);store.updateOperation(op.id(),"SUCCEEDED",null,payload);
            seedFailure(store.jobSummary(v.jobId()));
        }
        if(config.demo()&&store.operations().stream().noneMatch(op->Boolean.TRUE.equals(op.payload().get("demoRetryExample")))
                &&store.operations().stream().noneMatch(op->Set.of("QUEUED","RUNNING","PENDING_CONFIRMATION").contains(op.status()))
                &&store.jobs().stream().anyMatch(job->job.version()>0&&!"DELETED".equals(job.status())))createDemoRetryExample("demo");
    }
    /** 仅在 demo 中创建可操作的失败日期样例，不连接真实 Doris。 */
    public synchronized Operation createDemoRetryExample(String actor){
        require(config.demo(),"失败重试演示仅在 demo 模式提供");
        Job job=store.jobs().stream().filter(j->j.version()>0&&!"DELETED".equals(j.status())).findFirst().orElseThrow(()->new IllegalArgumentException("请先准备一个已发布的演示 Job"));
        Version version=job.versions().stream().filter(v->v.number()==job.version()).findFirst().orElseThrow();
        LocalDate start=LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(3);
        String token=UUID.randomUUID().toString(),target="dws_test.daily_summary";
        String template=SAMPLE_SQL.replace("DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)","${dt}");
        Backfill definition=new Backfill(job.id(),version.number(),"TEST","BATCH","SINGLE_DAY",start,start.plusDays(2),template,2);
        List<BackfillStep> steps=new ArrayList<>();
        for(int i=0;i<3;i++){
            LocalDate day=start.plusDays(i);String partition=doris.partition(target,"biz_date",day),label="bf_demo_"+token.replace("-","")+"_"+i;
            String sql="INSERT OVERWRITE TABLE "+policy.table(target)+"\nPARTITION ("+policy.identifier(partition)+")\nWITH LABEL "+label+"\n"+policy.renderDate(template,day,"SINGLE_DAY")+";";
            steps.add(new BackfillStep(day.toString(),partition,label,sql,i==0?"SUCCEEDED":"FAILED",1,i==0?null:"本地演示失败，可点击重试在示例库执行；此记录不代表真实 Doris 结果",null,null,Instant.now().toString()));
        }
        Map<String,Object> payload=base(job,version.number());payload.put("name","回填失败重试演示");payload.put("target",target);payload.put("backfill",definition);
        payload.put("steps",steps);payload.put("summaryStatus","FAILED");payload.put("demoRetryExample",true);
        BackfillPreview preview=new BackfillPreview(token,definition,target,steps);
        return store.tx(()->{
            Operation op=store.begin("demo-retry-"+token,actor,"BACKFILL",payload);store.createBackfill(op.id(),preview,version);
            for(BackfillStep step:steps)store.updateAttempt(op.id(),step);
            store.updateOperation(op.id(),"FAILED","本地失败重试演示：可单独重试或勾选批量重试",payload);return store.operation(op.id());
        });
    }
    /** 校验 SQL 和目标表归属，再保存验证草稿，不发布 Doris 调度。 */
    public Validation validate(Draft source,String actor){Draft d=policy.normalize(source);
        if(d.rollbackFrom()!=null){require(!blank(d.jobId()),"新增任务不能指定回滚来源");Job job=store.jobSummary(d.jobId());require(d.rollbackFrom()!=job.version()&&store.publishedVersion(job.id(),d.rollbackFrom())!=null,"请选择有效的历史发布版本");}
        doris.validate(d);
        for(Job j:store.currentJobs())require(j.id().equals(d.jobId())||!j.target().equals(d.target())||"DELETED".equals(j.status()),"该目标表已由其他 Job 管理，请先确认任务归属");
        String nativeName="platform_"+UUID.randomUUID().toString().replace("-","");return store.saveValidated(d,nativeName,policy.ddl(d,nativeName),actor);
    }
    /** 读取平台 Job；需要重载时核对 Doris 状态，查询失败则返回保存记录和提示。 */
    public Map<String,Object> jobs(boolean reload){List<Job> stored=store.jobs();String warning=null;
        if(reload){try{Map<String,DorisGateway.NativeJob> remote=new HashMap<>();for(var j:doris.jobs())remote.put(j.id(),j);
            stored=stored.stream().map(j->{if(j.nativeId()==null||"DELETED".equals(j.status()))return j;var n=remote.get(j.nativeId());return new Job(j.id(),j.name(),j.target(),n==null?"MISSING":n.status(),j.version(),j.nativeName(),j.nativeId(),j.createdAt(),j.tags(),j.versions(),j.description());}).toList();
        }catch(Exception e){warning=JdbcDorisGateway.redact(e.getMessage());}}
        Map<String,Object> result=new LinkedHashMap<>();result.put("jobs",stored);result.put("warning",warning);return result;
    }
    /** 生成操作的任务、版本及标签快照，避免后续变更覆盖历史信息。 */
    private Map<String,Object> base(Job job,int version){Map<String,Object> p=new LinkedHashMap<>();p.put("jobId",job.id());p.put("name",job.name());p.put("target",job.target());p.put("version",version);p.put("tags",job.tags());return p;}
    /** 检查试跑、版本并发及请求去重后登记发布，再异步切换 Doris 调度。 */
    public synchronized Operation publish(Publish request,String actor){
        require(request.confirmed(),"请确认试跑结果");
        Optional<Operation> previous=store.byKey(request.requestKey(),actor);
        if(previous.isPresent()){require(Objects.equals(previous.get().payload().get("submission"),store.object(store.json(request))),"相同请求标识不能用于不同内容");return previous.get();}
        Version version=store.version(request.versionId());Draft d=version.definition();
        require(Objects.equals(store.validation(version.id()).get("token"),request.token()),"验证凭证无效");
        require(version.publishedAt()==null,"该版本已发布，请重新编辑");
        queries.confirmable(request.queryId(),version);policy.validateSchedule(d.schedule());
        Job job=store.jobSummary(d.jobId());require(job.version()==d.baseVersion(),"生效版本已变化，请重新编辑验证");
        require(!"DELETED".equals(job.status()),"已删除任务不能发布");
        List<Tag> tags=store.checkedTags(job.id(),request.tagIds()==null?List.of():request.tagIds());
        require(request.publishNote()==null||request.publishNote().length()<=2000,"发布备注最多 2000 字");
        Map<String,Object> p=base(job,version.number());p.put("name",d.name());p.put("target",d.target());p.put("tags",tags);p.put("ddl",version.ddl());p.put("versionId",version.id());p.put("nativeName",version.nativeName());p.put("publishNote",Objects.toString(request.publishNote(),""));p.put("rollbackFrom",d.rollbackFrom());p.put("submission",request);
        Operation op=store.begin(request.requestKey(),actor,d.rollbackFrom()==null?"PUBLISH":"ROLLBACK",p);
        enqueue(op,record->{
            boolean dropped=false;
            try{
                Job before=store.jobSummary(job.id());require(before.version()==d.baseVersion(),"生效版本已变化");policy.validateSchedule(d.schedule());
                require(store.jobs().stream().noneMatch(j->!j.id().equals(job.id())&&!"DELETED".equals(j.status())&&j.target().equals(d.target())),"目标表已被其他任务使用");
                store.checkedTags(job.id(),tags.stream().map(Tag::id).toList());
                if(before.nativeId()!=null){
                    var old=nativeJob(before);store.saveTasks(before,doris.tasks(old.id()));
                    if("RUNNING".equals(old.status())){
                        record.payload().put("publishPausedJob",old);store.updateOperation(record.id(),"RUNNING",null,record.payload());
                        store.step(record.id(),"PAUSE_OLD",null,"RUNNING",null);doris.action(old,"PAUSE");
                    }
                    ensureIdle(old.id());store.step(record.id(),"DROP_OLD",null,"RUNNING",null);doris.action(old,"DROP");dropped=true;
                    record.payload().remove("publishPausedJob");store.updateOperation(record.id(),"RUNNING",null,record.payload());
                }
                store.step(record.id(),"CREATE_NEW",version.ddl(),"RUNNING",null);
                var created=doris.create(version.nativeName(),version.ddl(),d.target());record.payload().put("nativeId",created.id());
                Version published=store.activate(version,created,tags,request.publishNote());record.payload().put("version",published.number());store.updateOperation(record.id(),"SUCCEEDED",null,record.payload());store.step(record.id(),"ACTIVATED",null,"SUCCEEDED",null);
            }catch(Exception e){
                if(!dropped&&record.payload().containsKey("publishPausedJob")){
                    record.payload().put("publishAborted",true);
                    if(!restorePublishSchedule(record))throw new IllegalStateException("发布中断，原调度恢复尚未确认，请等待后台核对。原因："+e.getMessage(),e);
                }
                if(dropped)throw new IllegalStateException("旧调度已删除，新版本未能确认生效。请核对 Doris 后使用‘确认远端结果’，不要重复发布。原因："+e.getMessage(),e);throw e;
            }
        });return store.operation(op.id());
    }
    /** Only resume the exact old schedule when the replacement has not been created. */
    private boolean restorePublishSchedule(Operation op){
        if(!op.payload().containsKey("publishPausedJob"))return true;
        try{
            var old=store.convert(op.payload().get("publishPausedJob"),DorisGateway.NativeJob.class);
            var remote=doris.jobs();
            require(remote.stream().noneMatch(j->j.name().equals(op.payload().get("nativeName"))),"新调度已存在，需核对发布结果");
            var found=remote.stream().filter(j->j.id().equals(old.id())&&j.name().equals(old.name())).findFirst().orElseThrow(()->new IllegalStateException("原调度不存在，不能自动恢复"));
            if("PAUSED".equals(found.status()))doris.action(found,"RESUME");
            else require(Set.of("RUNNING","FINISHED").contains(found.status()),"原调度状态异常");
            op.payload().remove("publishPausedJob");op.payload().remove("resumeError");
            store.updateOperation(op.id(),op.status(),op.error(),op.payload());return true;
        }catch(Exception e){op.payload().put("resumeError",JdbcDorisGateway.redact(e.getMessage()));store.updateOperation(op.id(),op.status(),op.error(),op.payload());return false;}
    }
    /** Progress does not depend on an open browser; in-flight workers retain ownership. */
    @Scheduled(fixedDelay=30,initialDelay=5,timeUnit=TimeUnit.SECONDS)
    public void refreshBackgroundOperations(){
        for(Operation op:store.trackedBackfills())if(!scheduled.contains(op.id())&&!activeBackfills.contains(op.id())){
            try{refreshBackfill(op.id());}catch(Exception e){org.slf4j.LoggerFactory.getLogger(getClass()).warn("回填状态核对失败 {}",op.id(),e);}
        }
        for(Operation op:store.pendingPublishRestores())if(!scheduled.contains(op.id())){
            if(restorePublishSchedule(op))store.updateOperation(op.id(),"FAILED",op.error()==null?"发布中断，原调度已恢复，请重新验证发布":op.error(),op.payload());
        }
    }
    /** 只保存当前任务标签并记录操作，不修改 Doris 调度或正式版本号。 */
    public synchronized Operation saveTags(String id,JobTags request,String actor){
        require(request!=null&&request.tagIds()!=null,"请选择任务标签");
        var previous=store.byKey(request.requestKey(),actor);
        if(previous.isPresent()){
            require("TAG_UPDATE".equals(previous.get().type())&&id.equals(previous.get().jobId())
                &&Objects.equals(previous.get().payload().get("submission"),store.object(store.json(request))),"请求标识已被其他内容使用");
            return previous.get();
        }
        return store.tx(()->{
            Job job=store.jobSummary(id);List<Tag> tags=store.checkedTags(id,request.tagIds());
            Map<String,Object> payload=base(job,job.version());payload.put("previousTags",job.tags());payload.put("tags",tags);payload.put("submission",request);
            Operation op=store.begin(request.requestKey(),actor,"TAG_UPDATE",payload);
            store.saveJobTags(id,request.baseVersion(),tags);
            store.updateOperation(op.id(),"SUCCEEDED",null,payload);return store.operation(op.id());
        });
    }
    public synchronized Operation saveDescription(String id,JobDescription request,String actor){
        require(request!=null&&request.description()!=null,"请提供任务备注");
        require(request.description().length()<=2000,"任务备注最多 2000 字");
        var previous=store.byKey(request.requestKey(),actor);
        if(previous.isPresent()){
            require("DESCRIPTION_UPDATE".equals(previous.get().type())&&id.equals(previous.get().jobId())
                &&Objects.equals(previous.get().payload().get("submission"),store.object(store.json(request))),"请求标识已被其他内容使用");
            return previous.get();
        }
        return store.tx(()->{
            Job job=store.jobSummary(id);Map<String,Object> payload=base(job,job.version());
            payload.put("previousDescription",job.description());payload.put("description",request.description());payload.put("submission",request);
            Operation op=store.begin(request.requestKey(),actor,"DESCRIPTION_UPDATE",payload);
            store.saveJobDescription(id,request.baseVersion(),request.description());
            store.updateOperation(op.id(),"SUCCEEDED",null,payload);return store.operation(op.id());
        });
    }
    /** 按平台保存的 ID 和名称确认远端 Job 身份，避免操作其他调度。 */
    private DorisGateway.NativeJob nativeJob(Job job){return doris.jobs().stream().filter(n->n.id().equals(job.nativeId())&&n.name().equals(job.nativeName())).findFirst().orElseThrow(()->new IllegalArgumentException("原 Doris Job 已不存在或发生变化，请重新加载"));}
    /** 检查远端是否仍有活动 Task；有任务运行时拒绝切换或写入操作。 */
    private void ensureIdle(String nativeId){require(doris.tasks(nativeId).stream().noneMatch(r->Set.of("RUNNING","PENDING","QUEUED").contains(JdbcDorisGateway.field(r,"Status"))),"仍有执行中的 Task，请等待结束后重新操作");}
    /** 处理暂停、恢复及删除；草稿删除只记录平台状态，已发布任务异步操作 Doris。 */
    public synchronized Operation action(String id,Action request,String actor){
        require(Set.of("PAUSE","RESUME","DELETE").contains(request.action()),"操作无效");
        var previous=store.byKey(request.requestKey(),actor);if(previous.isPresent()){require(Objects.equals(previous.get().jobId(),id)&&Objects.equals(previous.get().type(),request.action()),"请求标识已被其他操作使用");return previous.get();}
        Job job=store.jobSummary(id);require(!"DELETED".equals(job.status()),"任务已删除");
        require(job.version()>0||"DELETE".equals(request.action()),"草稿尚未发布，不能暂停或恢复");
        if("DELETE".equals(request.action()))require(job.name().equals(request.confirmName()),"请输入完整 Job 名称确认删除");
        Map<String,Object> p=base(job,job.version());p.put("nativeId",job.nativeId());p.put("nativeName",job.nativeName());
        if(job.version()==0){
            p.put("draftOnly",true);
            return store.tx(()->{
                Operation op=store.begin(request.requestKey(),actor,"DELETE",p);
                store.updateOperation(op.id(),"SUCCEEDED",null,p);return store.operation(op.id());
            });
        }
        Operation op=store.begin(request.requestKey(),actor,request.action(),p);
        enqueue(op,record->{var nativeJob=nativeJob(job);store.saveTasks(job,doris.tasks(nativeJob.id()));
            boolean already="PAUSE".equals(request.action())&&"PAUSED".equals(nativeJob.status())||"RESUME".equals(request.action())&&"RUNNING".equals(nativeJob.status());
            if(!already)doris.action(nativeJob,"DELETE".equals(request.action())?"DROP":request.action());
            completeManagementAction(record,nativeJob.id());
        });return store.operation(op.id());
    }
    private void completeManagementAction(Operation op,String nativeId){
        store.tx(()->{
            if("DELETE".equals(op.type()))store.retire(op.jobId());
            if("RESUME".equals(op.type()))store.invalidateJobRuntimeState(nativeId);
            store.updateOperation(op.id(),"SUCCEEDED",null,op.payload());
            return null;
        });
    }
    /** 把已持久化请求加入后台队列，统一维护运行、失败及待确认状态。 */
    private void enqueue(Operation op,Consumer<Operation> action){
        if(!"QUEUED".equals(op.status())||!scheduled.add(op.id()))return;
        try{worker.submit(()->{
            Operation current=store.operation(op.id());
            if("BACKFILL".equals(current.type())){
                try{runBackfill(current);}finally{scheduled.remove(op.id());}
                return;
            }
            store.updateOperation(op.id(),"RUNNING",null,current.payload());
            try{action.accept(current);}catch(Exception e){
                String status=e instanceof IllegalArgumentException||e instanceof JdbcDorisGateway.RemoteError r&&!r.uncertain()?"FAILED":"PENDING_CONFIRMATION";
                store.updateOperation(op.id(),status,JdbcDorisGateway.redact(e.getMessage()),current.payload());
            }finally{scheduled.remove(op.id());}
        });}catch(RejectedExecutionException e){scheduled.remove(op.id());store.updateOperation(op.id(),"FAILED","后台队列已满，本次请求未执行",op.payload());}
    }
    /** 只读验证回填范围与模板，生成覆盖、测试建表和分区准备 SQL，确认前不写入。 */
    public BackfillPreview preview(Backfill b){return preview(b,true);}
    BackfillPreview preview(Backfill b,boolean cache){
        require(b!=null&&b.start()!=null&&b.end()!=null&&!b.end().isBefore(b.start()),"请选择正确的起止日期");
        long days=java.time.temporal.ChronoUnit.DAYS.between(b.start(),b.end())+1;require(days<=config.maxBackfillDays(),"回填最多 "+config.maxBackfillDays()+" 天");
        require(Set.of("DAILY","BATCH").contains(b.mode())&&Set.of("TEST","PROD").contains(b.environment()),"请选择执行方式和环境");
        batchSize(b);
        Job job=store.jobSummary(b.jobId());require(!"DELETED".equals(job.status()),"已删除任务不能回填");Version version=store.publishedVersion(job.id(),b.version());
        if("PROD".equals(b.environment()))require(b.version()==job.version(),"正式回填须使用当前生效版本；旧口径请先回滚或在测试环境验证");
        Draft source=version.definition();String target=source.target();if("TEST".equals(b.environment())){String[] parts=target.split("\\.");target=parts[0]+config.doris().testDatabaseSuffix()+"."+parts[1];}
        final String selectedTarget=target;
        policy.table(target);
        try(var checks=doris.openBackfillValidation()){
            boolean missing=!checks.tableExists(selectedTarget);
            require(!missing||"TEST".equals(b.environment()),"目标表不存在或无权访问");
            require(!"TEST".equals(b.environment())||!target.equals(source.target()),"测试库后缀不能为空，测试回填不能写入正式目标表");
            List<String> tableCreates=missing?List.of("CREATE DATABASE IF NOT EXISTS "+policy.identifier(target.split("\\.")[0])+";",
                    "CREATE TABLE IF NOT EXISTS "+policy.table(target)+" LIKE "+policy.table(source.target())+";"):List.of();
            String validationTarget=missing?source.target():target;

            String token=UUID.randomUUID().toString(),batchLabel="bf_"+token.replace("-","");List<BackfillStep> steps=new ArrayList<>();Map<String,String> partitionCreates=new LinkedHashMap<>();
            for(LocalDate day=b.start();!day.isAfter(b.end());day=day.plusDays(1)){
                String sql=policy.renderDate(b.sql(),day,b.templateMode());
                checks.validate(new Draft(job.id(),job.version(),source.name(),validationTarget,source.dateColumn(),"TEMPLATE",sql,"",source.schedule(),source.tagIds(),"",null));
                var partitionPlan=checks.planPartition(validationTarget,source.dateColumn(),day);
                String part=partitionPlan.name(),label=batchLabel+"_"+day.toString().replace("-","");
                String write="INSERT OVERWRITE TABLE "+policy.table(target)+"\nPARTITION ("+policy.identifier(part)+")\nWITH LABEL "+label+"\n"+sql+";";
                if(partitionPlan.createSql()!=null)partitionCreates.put(day.toString(),partitionPlan.createSql().replace(policy.table(validationTarget),policy.table(target)));
                steps.add(new BackfillStep(day.toString(),part,label,write,"QUEUED",1,null,null,null,null));
            }
            int size=batchSize(b);
            Backfill definition=new Backfill(b.jobId(),b.version(),b.environment(),b.mode(),b.templateMode(),b.start(),b.end(),b.sql(),size);
            BackfillPreview preview=new BackfillPreview(token,definition,target,steps,partitionCreates,tableCreates);if(cache)retainBatchPreviews(List.of(preview));return preview;
        }
    }
    synchronized void retainBatchPreviews(List<BackfillPreview> batch){
        previews.entrySet().removeIf(e->e.getValue().at().isBefore(Instant.now().minusSeconds(600)));
        long steps=previews.values().stream().mapToLong(e->e.preview().steps().size()).sum()+batch.stream().mapToLong(p->p.steps().size()).sum();
        require(steps<=100000,"预览缓存已满，请稍后再试");
        Instant now=Instant.now();for(var preview:batch)previews.put(preview.token(),new PreviewEntry(preview,now));
    }
    /** 确认并保存单 Job 回填请求，再加入后台执行队列。 */
    public synchronized Operation submitBackfill(BackfillSubmit request,String actor){
        Operation op=persistBackfill(request,actor,null);enqueue(op,this::runBackfill);return store.operation(op.id());
    }
    /** 在同一平台事务中登记批次及所有子请求，提交成功后再逐个排队执行。 */
    public synchronized List<Operation> submitBackfills(List<BackfillSubmit> requests,String actor,String groupId,String requestKey){
        List<Operation> operations=store.tx(()->{
            Map<String,Object> payload=new LinkedHashMap<>();payload.put("previewToken",groupId);
            Operation root=store.begin(requestKey,actor,"BACKFILL_BATCH",payload);
            List<Operation> children=requests.stream().map(r->persistBackfill(r,actor,groupId)).toList();
            payload.put("requestIds",children.stream().map(Operation::id).toList());
            store.updateOperation(root.id(),"SUCCEEDED",null,payload);return children;
        });
        List<Operation> queued=operations.stream().filter(op->"QUEUED".equals(op.status())&&scheduled.add(op.id())).toList();
        if(!queued.isEmpty())try{worker.submit(()->{
            for(Operation op:queued)try{runBackfill(store.operation(op.id()));}
            catch(Exception e){store.updateOperation(op.id(),"PENDING_CONFIRMATION",JdbcDorisGateway.redact(e.getMessage()),store.operation(op.id()).payload());}
            finally{scheduled.remove(op.id());}
        });}catch(RejectedExecutionException e){for(Operation op:queued){scheduled.remove(op.id());store.updateOperation(op.id(),"FAILED","后台队列已满，本次请求未执行",op.payload());}}
        return operations.stream().map(op->store.operation(op.id())).toList();
    }
    /** 校验确认、预览有效期和生效版本，去重并保存回填 SQL 快照。 */
    private Operation persistBackfill(BackfillSubmit request,String actor,String groupId){
        require(request.confirmed(),"请确认回填覆盖范围");var previous=store.byKey(request.requestKey(),actor);if(previous.isPresent()){require(Objects.equals(previous.get().payload().get("previewToken"),request.token()),"请求标识已被其他内容使用");return previous.get();}
        PreviewEntry entry=previews.get(request.token());require(entry!=null&&entry.at().isAfter(Instant.now().minusSeconds(600)),"预览已过期，请重新验证");
        BackfillPreview preview=entry.preview();Job job=store.jobSummary(preview.definition().jobId());Version version=store.publishedVersion(job.id(),preview.definition().version());
        require(!"DELETED".equals(job.status()),"Job 已删除");if("PROD".equals(preview.definition().environment()))require(job.version()==version.number(),"生效版本已变化，请重新预览");
        Map<String,Object> p=base(job,version.number());p.put("target",preview.target());p.put("previewToken",preview.token());p.put("backfill",preview.definition());p.put("steps",preview.steps());p.put("partitionCreates",preview.partitionCreates());p.put("tableCreates",preview.tableCreates());
        if(groupId!=null)p.put("groupId",groupId);
        Operation op=store.tx(()->{Operation record=store.begin(request.requestKey(),actor,"BACKFILL",p);store.createBackfill(record.id(),preview,version);return record;});
        return op;
    }
    /** 计算每批下发天数；逐日模式固定为 1，批次模式限制为 1 至 100。 */
    private int batchSize(Backfill b){
        if("DAILY".equals(b.mode()))return 1;
        int size=b.batchSize()==null?10:b.batchSize();
        require(size>=1&&size<=100,"每批天数必须为 1 到 100 的整数");return size;
    }
    /** 把操作载荷中的日期明细转换为可更新的步骤列表。 */
    private List<BackfillStep> steps(Operation op){Object raw=op.payload().get("steps");if(!(raw instanceof List<?> list))return new ArrayList<>();return new ArrayList<>(list.stream().map(s->store.convert(s,BackfillStep.class)).toList());}
    /** 复制日期步骤并替换状态、错误及完成时间，不修改原步骤对象。 */
    private BackfillStep change(BackfillStep s,String status,String error,Integer code,String sqlState){
        return new BackfillStep(s.date(),s.partition(),s.label(),s.sql(),status,s.attempt(),error,code,sqlState,
                Set.of("SUCCEEDED","FAILED","STOPPED").contains(status)?Instant.now().toString():null);
    }
    // Caller holds backfillLock. Persist payload and per-date attempts together.
    /** 汇总逐日状态并持久化请求与尝试；调用方需持有 backfillLock。 */
    private void saveBackfill(Operation op,List<BackfillStep> steps){
        boolean running=steps.stream().anyMatch(s->"RUNNING".equals(s.status()));
        boolean queued=steps.stream().anyMatch(s->"QUEUED".equals(s.status()));
        boolean failed=steps.stream().anyMatch(s->"FAILED".equals(s.status()));
        boolean stopped=steps.stream().anyMatch(s->"STOPPED".equals(s.status()));
        String state=activeBackfills.contains(op.id())||running?"RUNNING":stopped?"STOPPED":failed?"FAILED":queued?"RUNNING":"SUCCEEDED";
        op.payload().put("steps",steps);op.payload().put("summaryStatus",state);
        store.tx(()->{for(var step:steps)store.updateAttempt(op.id(),step);
            store.updateOperation(op.id(),state,"FAILED".equals(state)?"存在失败日期，请展开日志查看":null,op.payload());return null;});
    }
    /** 判断是否已请求停止后续回填下发。 */
    private boolean stopped(Operation op){return Boolean.TRUE.equals(op.payload().get("stopRequested"));}
    /** 从请求载荷恢复本次暂停的调度，只恢复平台实际接管的调度。 */
    private List<DorisGateway.NativeJob> pausedJobs(Operation op){
        Object raw=op.payload().get("pausedJobs");if(!(raw instanceof List<?> list))return List.of();
        return list.stream().map(j->store.convert(j,DorisGateway.NativeJob.class)).toList();
    }
    /** 恢复未完成回填的跟踪，保留已下发 SQL 的结果核对流程。 */
    private void recoverBackfills(){
        synchronized(backfillLock){for(Operation op:store.operations()){
            if(!"BACKFILL".equals(op.type()))continue;
            List<BackfillStep> steps=steps(op);boolean legacy=steps.stream().anyMatch(s->"PENDING_CONFIRMATION".equals(s.status()));
            if(!legacy&&!Set.of("RUNNING","QUEUED","PENDING_CONFIRMATION").contains(op.status()))continue;
            op.payload().put("stopRequested",true);
            for(int i=0;i<steps.size();i++){
                BackfillStep step=steps.get(i);
                if("QUEUED".equals(step.status()))steps.set(i,change(step,"STOPPED","服务重启，未下发日期已停止",null,null));
                else if("PENDING_CONFIRMATION".equals(step.status()))steps.set(i,change(step,Boolean.TRUE.equals(op.payload().get("example"))?"STOPPED":"RUNNING",null,null,null));
            }
            if(Boolean.TRUE.equals(op.payload().get("example"))){op.payload().put("steps",steps);store.updateOperation(op.id(),op.status(),op.error(),op.payload());}
            /** 汇总逐日状态并持久化请求与尝试；调用方需持有 backfillLock。 */
            else saveBackfill(op,steps);
        }}
    }
    /** 停止尚未下发的业务日期；已经提交的写入仍继续确认结果。 */
    public Operation stopBackfill(String id){
        synchronized(backfillLock){
            Operation op=store.operation(id);
            require("BACKFILL".equals(op.type())&&!Boolean.TRUE.equals(op.payload().get("example")),"只能停止真实回填任务");
            if(stopped(op))return op;
            require(Set.of("QUEUED","RUNNING").contains(op.status()),"回填已结束");
            op.payload().put("stopRequested",true);op.payload().put("stoppedAt",Instant.now().toString());
            List<BackfillStep> steps=steps(op);
            for(int i=0;i<steps.size();i++)if("QUEUED".equals(steps.get(i).status()))steps.set(i,change(steps.get(i),"STOPPED","用户停止，未下发",null,null));
            saveBackfill(op,steps);return store.operation(id);
        }
    }
    /** 按保存的 SQL 执行回填，准备测试表和日分区，协调调度并持久化逐日结果。 */
    private void runBackfill(Operation original){
        String id=original.id();
        try{
            synchronized(backfillLock){
                Operation op=store.operation(id);if(stopped(op))return;
                activeBackfills.add(id);saveBackfill(op,steps(op));
            }
            Operation initial=store.operation(id);Backfill b=store.convert(initial.payload().get("backfill"),Backfill.class);
            Job job=store.jobSummary(b.jobId());require(!"DELETED".equals(job.status()),"Job 已删除");
            if("PROD".equals(b.environment()))require(job.version()==b.version(),"生效版本已变更，请重新预览");
            Version version=store.publishedVersion(job.id(),b.version());
            Object tableCreates=initial.payload().get("tableCreates");
            if("TEST".equals(b.environment())&&tableCreates instanceof List<?> ddls&&!ddls.isEmpty()){
                int number=0;
                for(Object ddl:ddls){
                    if(stopped(store.operation(id)))return;
                    String code="PREPARE_TEST_TABLE_"+(++number),sql=ddl.toString();
                    store.step(id,code,sql,"RUNNING",null);
                    try{doris.write(sql);store.step(id,code,sql,"SUCCEEDED",null);}
                    catch(Exception e){store.step(id,code,sql,"FAILED",JdbcDorisGateway.redact(e.getMessage()));throw e;}
                }
                Draft source=version.definition();
                doris.validate(new Draft(job.id(),job.version(),source.name(),initial.target(),source.dateColumn(),"TEMPLATE",
                    policy.renderDate(b.sql(),b.start(),b.templateMode()),"",source.schedule(),source.tagIds(),"",null));
            }
            // Pause only schedules that this platform owns; retain the original paused state.
            for(Job writer:store.currentJobs())if(writer.target().equals(initial.target())&&writer.nativeId()!=null&&!"DELETED".equals(writer.status())){
                if(stopped(store.operation(id)))return;
                var nativeJob=nativeJob(writer);
                if("RUNNING".equals(nativeJob.status())){
                    // Persist intent before the remote pause so a timeout does not lose ownership.
                    synchronized(backfillLock){Operation op=store.operation(id);List<DorisGateway.NativeJob> paused=new ArrayList<>(pausedJobs(op));paused.add(nativeJob);op.payload().put("pausedJobs",paused);saveBackfill(op,steps(op));}
                    doris.action(nativeJob,"PAUSE");
                }
                ensureIdle(nativeJob.id());
            }
            for(;;){
                List<BackfillStep> batch;
                synchronized(backfillLock){
                    Operation op=store.operation(id);if(stopped(op))break;
                    List<BackfillStep> all=steps(op);
                    if(all.stream().anyMatch(step->"RUNNING".equals(step.status())))break;
                    batch=all.stream().filter(step->"QUEUED".equals(step.status())).limit(batchSize(b)).toList();
                }
                if(batch.isEmpty())break;
                for(BackfillStep step:batch){
                    if(stopped(store.operation(id)))break;
                    var plan=doris.planPartition(initial.target(),version.definition().dateColumn(),LocalDate.parse(step.date()));
                    require(plan.name().equals(step.partition()),"分区结构已变化，请重新预览");
                    String code="CREATE_PARTITION_"+step.date().replace("-","");
                    if(plan.createSql()!=null)store.step(id,code,step.attempt(),plan.createSql(),"RUNNING",null);
                    try{
                        if(plan.createSql()!=null)require(doris.ensurePartition(initial.target(),version.definition().dateColumn(),LocalDate.parse(step.date())).equals(step.partition()),"分区结构已变化，请重新预览");
                        if(plan.createSql()!=null)store.step(id,code,step.attempt(),plan.createSql(),"SUCCEEDED",null);
                    }catch(Exception error){
                        if(plan.createSql()!=null)store.step(id,code,step.attempt(),plan.createSql(),error instanceof JdbcDorisGateway.RemoteError remote&&remote.uncertain()?"PENDING_CONFIRMATION":"FAILED",JdbcDorisGateway.redact(error.getMessage()));
                        throw error;
                    }
                }
                // Commit this batch as in flight before releasing the stop/dispatch lock.
                synchronized(backfillLock){
                    Operation op=store.operation(id);if(stopped(op))break;
                    List<BackfillStep> all=steps(op);Set<String> labels=new HashSet<>(batch.stream().map(BackfillStep::label).toList());
                    for(int i=0;i<all.size();i++)if(labels.contains(all.get(i).label()))all.set(i,change(all.get(i),"RUNNING",null,null,null));
                    saveBackfill(op,all);
                }
                List<DorisGateway.WriteResult> results;
                try{results=doris.writeBatch(batch.stream().map(BackfillStep::sql).toList());}
                catch(Exception e){String state=e instanceof JdbcDorisGateway.RemoteError r&&!r.uncertain()?"FAILED":"RUNNING";
                    results=Collections.nCopies(batch.size(),new DorisGateway.WriteResult(state,JdbcDorisGateway.redact(e.getMessage()),e instanceof JdbcDorisGateway.RemoteError r?r.code:null,e instanceof JdbcDorisGateway.RemoteError r?r.sqlState:null));}
                synchronized(backfillLock){
                    Operation op=store.operation(id);List<BackfillStep> all=steps(op);
                    for(int n=0;n<batch.size();n++){
                        var result=n<results.size()?results.get(n):new DorisGateway.WriteResult("RUNNING","驱动未返回执行结果",null,null);
                        for(int i=0;i<all.size();i++)if(all.get(i).label().equals(batch.get(n).label())&&"RUNNING".equals(all.get(i).status())){
                            String state=Set.of("SUCCEEDED","FAILED").contains(result.status())?result.status():"RUNNING";
                            all.set(i,change(all.get(i),state,result.error(),result.code(),result.sqlState()));
                        }
                    }
                    saveBackfill(op,all);
                    if(all.stream().anyMatch(step->"RUNNING".equals(step.status())))break;
                    if("DAILY".equals(b.mode())&&currentRunFailed(op,all))break;
                }
            }
        }catch(Exception e){
            synchronized(backfillLock){Operation op=store.operation(id);List<BackfillStep> all=steps(op);
                for(int i=0;i<all.size();i++)if("QUEUED".equals(all.get(i).status()))all.set(i,change(all.get(i),"FAILED",JdbcDorisGateway.redact(e.getMessage()),null,null));
                saveBackfill(op,all);
            }
        }finally{
            synchronized(backfillLock){activeBackfills.remove(id);Operation op=store.operation(id);saveBackfill(op,steps(op));}
            resumeBackfillJobs(id);
        }
    }
    /** 回填确认结束后恢复本次暂停的调度，恢复失败则保留错误供后续处理。 */
    private void resumeBackfillJobs(String id){
        Operation snapshot;
        synchronized(backfillLock){
            snapshot=store.operation(id);
            if(Set.of("RUNNING","QUEUED").contains(snapshot.status())||pausedJobs(snapshot).isEmpty()||!resumingBackfills.add(id))return;
        }
        try{
            for(var job:pausedJobs(snapshot))doris.action(job,"RESUME");
            synchronized(backfillLock){Operation op=store.operation(id);op.payload().remove("pausedJobs");op.payload().remove("resumeError");saveBackfill(op,steps(op));}
        }catch(Exception e){synchronized(backfillLock){Operation op=store.operation(id);op.payload().put("resumeError",JdbcDorisGateway.redact(e.getMessage()));saveBackfill(op,steps(op));}}
        finally{resumingBackfills.remove(id);}
    }
    /** 读取操作；按需核对回填进度，不把加载当作重新提交。 */
    public Operation operation(String id,boolean reload){
        Operation op=store.operation(id);
        if("BACKFILL".equals(op.type())&&(reload||Set.of("RUNNING","QUEUED").contains(op.status())))return refreshBackfill(id);
        return op;
    }
    /** 按 Label 查询已下发写入的结果，推进后续日期并恢复原调度，不重发未知写入。 */
    private Operation refreshBackfill(String id){
        Operation snapshot=store.operation(id);
        if(Boolean.TRUE.equals(snapshot.payload().get("example"))||!refreshingBackfills.add(id))return snapshot;
        try{
            Map<String,DorisGateway.WriteResult> results=new HashMap<>();String warning=null;
            for(BackfillStep step:steps(snapshot))if("RUNNING".equals(step.status())){
                try{results.put(step.label(),doris.writeStatus(snapshot.target(),step.label()));}
                catch(Exception e){warning="状态更新失败："+JdbcDorisGateway.redact(e.getMessage());break;}
            }
            synchronized(backfillLock){
                Operation op=store.operation(id);List<BackfillStep> all=steps(op);
                for(int i=0;i<all.size();i++){
                    BackfillStep step=all.get(i);var result=results.get(step.label());
                    if(result!=null&&"RUNNING".equals(step.status()))all.set(i,change(step,result.status(),result.error(),result.code(),result.sqlState()));
                }
                if(warning==null)op.payload().remove("refreshError");else op.payload().put("refreshError",warning);
                op.payload().put("lastRefreshedAt",Instant.now().toString());saveBackfill(op,all);
                boolean hasQueued=all.stream().anyMatch(step->"QUEUED".equals(step.status()));
                boolean hasRunning=all.stream().anyMatch(step->"RUNNING".equals(step.status()));
                Backfill b=store.convert(op.payload().get("backfill"),Backfill.class);
                boolean dailyFailed=b!=null&&"DAILY".equals(b.mode())&&currentRunFailed(op,all);
                if(hasQueued&&!hasRunning&&!dailyFailed&&!stopped(op)&&!scheduled.contains(id)&&!activeBackfills.contains(id)){
                    store.updateOperation(id,"QUEUED",null,op.payload());enqueue(store.operation(id),this::runBackfill);
                }
            }
            resumeBackfillJobs(id);return store.operation(id);
        }finally{refreshingBackfills.remove(id);}
    }
    /** 判断当前执行轮次是否有失败日期，供逐日模式停止后续下发。 */
    private boolean currentRunFailed(Operation op,List<BackfillStep> all){
        Object selected=op.payload().get("retryDates");
        return all.stream().anyMatch(step->"FAILED".equals(step.status())&&(!(selected instanceof List<?> dates)||dates.contains(step.date())));
    }
    /** 只为允许重试的失败日期创建新尝试，保留成功日期并重新排队。 */
    public Operation retry(String id){return retry(id,null);}
    /** 只为允许重试的失败日期创建新尝试，保留成功日期并重新排队。 */
    public synchronized Operation retry(String id,BackfillRetry request){
        synchronized(backfillLock){Operation op=store.operation(id);
            require("BACKFILL".equals(op.type())&&!Boolean.TRUE.equals(op.payload().get("example")),"示例记录不能重试");
            require(Set.of("FAILED","STOPPED").contains(op.status())&&!activeBackfills.contains(id)&&!scheduled.contains(id)&&!resumingBackfills.contains(id),"请等待正在执行的日期结束后重试");
            require(store.operations().stream().noneMatch(other->!other.id().equals(id)&&Set.of("QUEUED","RUNNING","PENDING_CONFIRMATION").contains(other.status())&&(other.jobId().equals(op.jobId())||other.target().equals(op.target()))),"该任务或目标表已有未完成操作，请先处理");
            List<BackfillStep> all=steps(op);
            Set<String> selected=new LinkedHashSet<>();
            if(request==null||request.dates()==null)all.stream().filter(step->"FAILED".equals(step.status())).map(BackfillStep::date).forEach(selected::add);
            else for(LocalDate day:request.dates()){require(day!=null,"重试日期不能为空");selected.add(day.toString());}
            require(!selected.isEmpty(),"请选择要重试的失败日期");
            for(String day:selected)require(all.stream().anyMatch(step->day.equals(step.date())&&"FAILED".equals(step.status())),"只能重试失败日期："+day);
            store.tx(()->{
                for(int i=0;i<all.size();i++){var step=all.get(i);
                    if("QUEUED".equals(step.status())){all.set(i,change(step,"STOPPED","本次仅重试选定的失败日期，未下发日期保持停止",null,null));continue;}
                    if(!selected.contains(step.date()))continue;
                    String label="bf_retry_"+UUID.randomUUID().toString().replace("-","");
                    var next=new BackfillStep(step.date(),step.partition(),label,step.sql().replace(step.label(),label),"QUEUED",step.attempt()+1,null,null,null,null);
                    all.set(i,next);store.appendAttempt(id,op.target(),next);
                }
                op.payload().put("steps",all);op.payload().put("retryDates",new ArrayList<>(selected));op.payload().put("stopRequested",false);op.payload().put("summaryStatus","QUEUED");
                store.updateOperation(id,"QUEUED",null,op.payload());return null;
            });
            enqueue(store.operation(id),this::runBackfill);return store.operation(id);
        }
    }
    /** 核对待确认的远端发布或管理操作，再修正平台状态，避免盲目重发。 */
    public synchronized Operation reconcile(String id){Operation op=store.operation(id);require("PENDING_CONFIRMATION".equals(op.status()),"只有待确认操作需要核对");
        if(Set.of("PUBLISH","ROLLBACK").contains(op.type())){
            Version version=store.version(Objects.toString(op.payload().get("versionId")));String nativeName=version.nativeName();var found=doris.jobs().stream().filter(j->j.name().equals(nativeName)).findFirst();
            if(found.isEmpty())return op;
            String expected=version.ddl().substring(version.ddl().indexOf("DO INSERT")+3).replaceFirst(";\\s*$","").replaceAll("\\s+"," ").trim();
            String actual=found.get().sql().replaceFirst(";\\s*$","").replaceAll("\\s+"," ").trim();
            require(config.demo()||expected.equals(actual),"远端 SQL 与发布内容无法核对，请人工检查；保留待确认");
            Job job=store.jobSummary(op.jobId());
            if(version.publishedAt()==null)version=store.activate(version,found.get(),store.checkedTags(job.id(),op.tags().stream().map(Tag::id).toList()),Objects.toString(op.payload().get("publishNote"),""));
            else require(found.get().id().equals(version.nativeId()),"远端 Job 与已发布版本不一致");
            op.payload().put("version",version.number());
            store.updateOperation(id,"SUCCEEDED",null,op.payload());
        }else if(Set.of("PAUSE","RESUME","DELETE").contains(op.type())){
            String nativeId=Objects.toString(op.payload().get("nativeId"));var remote=doris.jobs();var nativeJob=remote.stream().filter(j->j.id().equals(nativeId)).findFirst();
            boolean done="DELETE".equals(op.type())?nativeJob.isEmpty():nativeJob.isPresent()&&("PAUSE".equals(op.type())?"PAUSED":"RUNNING").equals(nativeJob.get().status());
            if(done)completeManagementAction(op,nativeId);
        }else throw new IllegalArgumentException("该操作不支持远端核对，请使用回填记录中的重载");
        return store.operation(id);
    }
    /** 汇总平台操作和 Task 快照；重载时同步远端运行记录。 */
    public Map<String,Object> runs(boolean reload){
        List<String> warnings=new ArrayList<>();
        for(Operation op:store.operations())if("BACKFILL".equals(op.type())&&!Boolean.TRUE.equals(op.payload().get("example"))&&(reload||Set.of("RUNNING","QUEUED").contains(op.status()))){
            try{Operation updated=refreshBackfill(op.id());if(updated.payload().get("refreshError")!=null)warnings.add(updated.payload().get("refreshError").toString());}
            catch(Exception e){warnings.add(JdbcDorisGateway.redact(e.getMessage()));}
        }
        Set<String> unfinished=new HashSet<>();
        for(var task:store.taskSnapshots())if(Set.of("RUNNING","PENDING","QUEUED").contains(JdbcDorisGateway.field(task,"Status")))unfinished.add(JdbcDorisGateway.field(task,"JobId"));
        Set<String> loaded=new HashSet<>();
        for(Job job:store.jobs())for(Version version:job.versions())if(version.nativeId()!=null&&(reload||unfinished.contains(version.nativeId()))&&loaded.add(version.nativeId())){
            try{store.saveTasks(job,doris.tasks(version.nativeId()));}catch(Exception e){warnings.add(JdbcDorisGateway.redact(e.getMessage()));}
        }
        List<Map<String,Object>> taskRows=store.taskSnapshots();
        try{taskRows=doris.normalizeTaskTimes(taskRows);}catch(Exception e){warnings.add("Task 时区转换失败："+JdbcDorisGateway.redact(e.getMessage()));}
        Map<String,Object> result=new LinkedHashMap<>();result.put("operations",store.operations());result.put("tasks",taskRows);result.put("warning",warnings.isEmpty()?null:String.join("；",warnings));return result;
    }
    /** 构造静态失败记录供 demo 展示错误日志，不执行真实业务回填。 */
    private void seedFailure(Job job){Map<String,Object> p=base(job,job.version());p.put("example",true);LocalDate start=LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(3);List<BackfillStep> steps=new ArrayList<>();
        for(int i=0;i<3;i++){LocalDate day=start.plusDays(i);String status=List.of("SUCCEEDED","FAILED","STOPPED").get(i),label="bf_example_"+i,partition="p"+day.toString().replace("-","");String sql="INSERT OVERWRITE TABLE "+job.target()+" PARTITION ("+partition+") WITH LABEL "+label+"\n"+SAMPLE_SQL.replace("DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY)","CAST('"+day+"' AS DATE)")+";";steps.add(new BackfillStep(day.toString(),partition,label,sql,status,1,i==1?"示例 Doris 返回：errCode = 2, detailMessage = Unknown partition '"+partition+"' in table '"+job.target()+"'":i==2?"示例：用户停止，未下发":null,i==1?1105:null,i==1?"HY000":i==2?"08000":null,Instant.now().toString()));}
        p.put("steps",steps);p.put("summaryStatus","FAILED");Operation op=store.begin("seed-backfill-001","demo","BACKFILL",p);store.updateOperation(op.id(),"FAILED","示例数据：回填失败",p);
    }
    /** 服务关闭时停止后台执行器，释放线程资源。 */
    @PreDestroy public void close(){worker.shutdownNow();}
}
