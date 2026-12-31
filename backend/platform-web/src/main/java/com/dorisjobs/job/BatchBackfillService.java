package com.dorisjobs.job;

import com.dorisjobs.sql.BackfillTemplates;
import com.dorisjobs.JdbcDorisGateway;
import com.dorisjobs.PlatformStore;

import static com.dorisjobs.model.Models.*;
import static com.dorisjobs.sql.SqlPolicy.*;
import java.time.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;
import java.util.concurrent.*;
import jakarta.annotation.PreDestroy;

@Service
public class BatchBackfillService {
    private record Entry(BatchBackfillPreview preview,String actor){}
    private final Map<String,Entry> previews=new ConcurrentHashMap<>();
    private final PlatformService platform;
    private final PlatformStore store;
    /** 注入所需依赖，初始化本组件使用的执行资源和配置。 */
    public BatchBackfillService(PlatformService platform,PlatformStore store){this.platform=platform;this.store=store;}
    /** 从已发布版本生成日期模板建议，供用户核对后回填。 */
    public Map<String,String> template(String jobId,int version){
        var selected=store.publishedVersion(jobId,version);
        String sql=BackfillTemplates.suggest(selected.definition().computeSql(),selected.definition().dateColumn());
        return Map.of("sql",sql,"templateMode","SINGLE_DAY","dateColumn",selected.definition().dateColumn());
    }
    private static class Progress {
        final String actor; final int total; volatile int completed; volatile String status="QUEUED", error; volatile BatchBackfillPreview result; final Instant created=Instant.now();
        Progress(String actor,int total){this.actor=actor;this.total=total;}
    }
    private final Map<String,Progress> progress=new ConcurrentHashMap<>();
    private final ExecutorService previewWorker=new ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(9));
    @PreDestroy public void close(){previewWorker.shutdownNow();}
    private void validateRequest(BatchBackfill request){
        require(request!=null&&request.jobs()!=null&&!request.jobs().isEmpty(),"请至少选择一个 Job");
        require(request.jobs().stream().map(Backfill::jobId).distinct().count()==request.jobs().size(),"同一个 Job 不能重复选择");
        long units=0;
        for(Backfill b:request.jobs()){
            require(b.start()!=null&&b.end()!=null&&!b.end().isBefore(b.start()),"请选择正确的日期范围");
            units+=java.time.temporal.ChronoUnit.DAYS.between(b.start(),b.end())+1;
            require(units<=10000,"单批最多预览 10000 个 Job 日期组合，请缩小日期范围或分批提交");
        }
    }
    public synchronized Map<String,Object> startPreview(BatchBackfill request,String actor){
        validateRequest(request);
        progress.entrySet().removeIf(e->Set.of("SUCCEEDED","FAILED").contains(e.getValue().status)&&e.getValue().created.isBefore(Instant.now().minusSeconds(1200)));
        require(progress.size()<10,"批量预览过多，请稍后再试");
        String id=UUID.randomUUID().toString();Progress state=new Progress(actor,request.jobs().size());progress.put(id,state);
        try{previewWorker.submit(()->{
            state.status="RUNNING";
            try{state.result=buildPreview(request,actor,state);state.status="SUCCEEDED";}
            catch(Exception e){state.error=JdbcDorisGateway.redact(e.getMessage());state.status="FAILED";}
        });}catch(RejectedExecutionException e){progress.remove(id);throw new IllegalArgumentException("预览队列已满，请稍后再试");}
        return Map.of("id",id);
    }
    public Map<String,Object> previewProgress(String id,String actor){
        Progress state=progress.get(id);require(state!=null&&state.actor.equals(actor),"预览不存在或不属于当前用户，请重新预览");
        Map<String,Object> result=new LinkedHashMap<>();result.put("status",state.status);result.put("completed",state.completed);result.put("total",state.total);
        if(state.error!=null)result.put("error",state.error);
        if("SUCCEEDED".equals(state.status))result.put("preview",compact(state.result));return result;
    }
    /** 校验多选数量及总日期量，逐个只读预览并收集问题，全部通过才允许提交。 */
    public synchronized BatchBackfillPreview preview(BatchBackfill request,String actor){
        validateRequest(request);return buildPreview(request,actor,null);
    }
    private final Object previewBuildLock=new Object();
    private BatchBackfillPreview buildPreview(BatchBackfill request,String actor,Progress state){
        synchronized(previewBuildLock){return buildPreviewLocked(request,actor,state);}
    }
    private BatchBackfillPreview buildPreviewLocked(BatchBackfill request,String actor,Progress state){
        previews.entrySet().removeIf(e->Instant.parse(e.getValue().preview().expiresAt()).isBefore(Instant.now()));require(previews.size()<10,"批量预览过多，请稍后再试");
        List<BackfillPreview> result=new ArrayList<>();List<Map<String,String>> issues=new ArrayList<>();
        for(Backfill definition:request.jobs())try{result.add(platform.preview(definition,false));}catch(Exception e){issues.add(Map.of("jobId",definition.jobId(),"error",JdbcDorisGateway.redact(e.getMessage())));}finally{if(state!=null)state.completed++;}
        String token=UUID.randomUUID().toString();var preview=new BatchBackfillPreview(token,result,issues,Instant.now().plusSeconds(600).toString());
        if(issues.isEmpty()){platform.retainBatchPreviews(result);previews.put(token,new Entry(preview,actor));}return preview;
    }
    public Map<String,Object> compact(BatchBackfillPreview preview){
        List<Map<String,Object>> jobs=new ArrayList<>();for(var entry:preview.jobs()){
            List<Map<String,Object>> steps=new ArrayList<>();for(int i=0;i<entry.steps().size();i++){var step=entry.steps().get(i);steps.add(Map.of("date",step.date(),"partition",step.partition(),"sql",i==0?step.sql():""));}
            var first=entry.steps().getFirst();Map<String,String> creates=entry.partitionCreates().containsKey(first.date())?Map.of(first.date(),entry.partitionCreates().get(first.date())):Map.of();
            jobs.add(Map.of("definition",entry.definition(),"target",entry.target(),"steps",steps,"partitionCreates",creates,"partitionCreateCount",entry.partitionCreates().size(),"tableCreates",entry.tableCreates()));
        }return Map.of("token",preview.token(),"expiresAt",preview.expiresAt(),"issues",preview.issues(),"jobs",jobs);
    }
    public Map<String,Object> previewStep(String token,String actor,String jobId,String date){
        var entry=previews.get(token);require(entry!=null&&entry.actor().equals(actor)&&Instant.parse(entry.preview().expiresAt()).isAfter(Instant.now()),"预览已过期，请重新验证");
        var job=entry.preview().jobs().stream().filter(j->j.definition().jobId().equals(jobId)).findFirst().orElseThrow(()->new IllegalArgumentException("任务不在预览中"));
        var step=job.steps().stream().filter(s->s.date().equals(date)).findFirst().orElseThrow(()->new IllegalArgumentException("日期不在预览中"));return Map.of("step",step,"createSql",job.partitionCreates().getOrDefault(date,""));
    }
    /** 核对操作者、确认及有效期；利用持久化批次记录去重后提交所有子请求。 */
    public synchronized List<Operation> submit(BatchBackfillSubmit request,String actor){
        require(request!=null&&request.confirmed(),"请确认所有 Job 的目标表、SQL 和覆盖范围");require(!blank(request.requestKey())&&!blank(request.token()),"缺少请求或预览标识");
        var previous=store.byKey(request.requestKey(),actor);
        if(previous.isPresent()){
            Operation root=previous.get();require("BACKFILL_BATCH".equals(root.type())&&request.token().equals(root.payload().get("previewToken")),"请求标识已被其他内容使用");
            return ((List<?>)root.payload().get("requestIds")).stream().map(id->store.operation(id.toString())).toList();
        }
        require(store.operations().stream().noneMatch(op->"BACKFILL_BATCH".equals(op.type())&&request.token().equals(op.payload().get("previewToken"))),"该批次预览已提交，请重新预览");
        Entry entry=previews.get(request.token());require(entry!=null&&actor.equals(entry.actor()),"批量预览不存在或不属于当前用户，请重新预览");
        var preview=entry.preview();
        // Replays remain valid after preview expiry only when every child request was already recorded.
        List<BackfillSubmit> requests=preview.jobs().stream().map(p->new BackfillSubmit(p.token(),true,
            UUID.nameUUIDFromBytes(("batch:"+actor+":"+request.requestKey()+":"+p.definition().jobId()).getBytes(StandardCharsets.UTF_8)).toString())).toList();
        boolean replay=requests.stream().allMatch(r->store.byKey(r.requestKey(),actor).isPresent());
        require(replay||Instant.parse(preview.expiresAt()).isAfter(Instant.now()),"预览已过期，请重新核对");
        return platform.submitBackfills(requests,actor,preview.token(),request.requestKey());
    }
}
