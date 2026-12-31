package com.dorisjobs.job;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.JdbcDorisGateway;
import com.dorisjobs.PlatformStore;

import static com.dorisjobs.model.Models.*;
import static com.dorisjobs.sql.SqlPolicy.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import jakarta.annotation.PreDestroy;

/** Executes only the exact SQL of a server-issued preview of the active published version. */
@Service
public class ManualRunService {
    private final PlatformStore store;
    private final DorisGateway doris;
    private final ExecutorService worker=new ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(16));
    private final Map<String,PreviewEntry> previews=new ConcurrentHashMap<>();
    private final Set<String> active=ConcurrentHashMap.newKeySet(),refreshing=ConcurrentHashMap.newKeySet();
    private record PreviewEntry(ManualRunPreview preview,String actor){}
    /** 注入所需依赖，初始化本组件使用的执行资源和配置。 */
    public ManualRunService(PlatformStore store,DorisGateway doris){this.store=store;this.doris=doris;}

    /** 取得可立即执行的生效版本，拒绝草稿及已删除任务。 */
    private Version current(Job job){
        require(job.version()>0&&!"DELETED".equals(job.status()),"请先发布 Job，已删除任务不能立即执行");
        return job.versions().stream().filter(v->v.number()==job.version()&&v.publishedAt()!=null).findFirst().orElseThrow(()->new IllegalArgumentException("未找到当前生效版本"));
    }
    /** 验证当前版本并生成带独立 Label 的完整 INSERT 预览，绑定操作者且限时有效。 */
    public synchronized ManualRunPreview preview(String id,String actor){
        previews.entrySet().removeIf(e->Instant.parse(e.getValue().preview().expiresAt()).isBefore(Instant.now()));
        require(previews.size()<20,"立即执行预览过多，请稍后再试");
        Job job=store.jobSummary(id);Version version=current(job);doris.validate(version.definition());
        int offset=version.ddl().indexOf("\nDO INSERT INTO ");require(offset>=0,"版本未保存可立即执行的 INSERT SQL");
        String body=version.ddl().substring(offset+4).replaceFirst(";\\s*$","");
        Matcher insert=Pattern.compile("(?is)^(INSERT\\s+INTO\\s+[`\\w.]+)(.*)$").matcher(body);
        require(insert.matches(),"版本中的 INSERT SQL 无效");
        String token=UUID.randomUUID().toString(),label="manual_"+token.replace("-","");
        String sql=insert.group(1)+" WITH LABEL "+label+insert.group(2)+";";
        ManualRunPreview preview=new ManualRunPreview(token,id,job.name(),version.id(),version.number(),job.target(),label,sql,Instant.now().plusSeconds(600).toString());
        previews.put(token,new PreviewEntry(preview,actor));return preview;
    }
    /** 校验确认、预览和版本，按请求键去重后持久化并异步执行保存的 SQL。 */
    public synchronized Operation submit(String id,ManualRunSubmit request,String actor){
        require(request!=null&&request.confirmed(),"请核对完整 SQL 并二次确认立即执行");
        require(!blank(request.requestKey())&&!blank(request.token()),"缺少预览或请求标识");
        var previous=store.byKey(request.requestKey(),actor);
        if(previous.isPresent()){
            require("MANUAL_RUN".equals(previous.get().type())&&id.equals(previous.get().jobId())&&Objects.equals(previous.get().payload().get("previewToken"),request.token()),"请求标识已被其他内容使用");
            return previous.get();
        }
        PreviewEntry entry=previews.get(request.token());
        require(entry!=null&&actor.equals(entry.actor())&&id.equals(entry.preview().jobId()),"立即执行预览无效，请重新打开");
        ManualRunPreview preview=entry.preview();require(Instant.parse(preview.expiresAt()).isAfter(Instant.now()),"预览已过期，请重新核对 SQL");
        require(store.operations().stream().noneMatch(op->"MANUAL_RUN".equals(op.type())&&preview.token().equals(op.payload().get("previewToken"))),"该预览已提交，请重新打开立即执行");
        Job job=store.jobSummary(id);Version version=current(job);require(version.id().equals(preview.versionId()),"生效版本已变化，请重新预览 SQL");
        Map<String,Object> p=new LinkedHashMap<>();p.put("jobId",id);p.put("name",job.name());p.put("target",preview.target());p.put("version",preview.version());p.put("tags",job.tags());
        p.put("versionId",version.id());p.put("nativeId",job.nativeId());p.put("nativeName",job.nativeName());p.put("sql",preview.sql());p.put("label",preview.label());p.put("previewToken",preview.token());p.put("submitted",false);
        Operation op=store.begin(request.requestKey(),actor,"MANUAL_RUN",p);active.add(op.id());
        try{worker.submit(()->{try{execute(op.id());}finally{active.remove(op.id());}});}
        catch(RejectedExecutionException e){active.remove(op.id());store.updateOperation(op.id(),"FAILED","执行队列已满，SQL 未提交",p);}
        return store.operation(op.id());
    }
    /** 按保存的 ID 和名称定位原生 Job，避免误操作同名替代调度。 */
    private DorisGateway.NativeJob remote(Operation op){
        return doris.jobs().stream().filter(j->j.id().equals(op.payload().get("nativeId"))&&j.name().equals(op.payload().get("nativeName"))).findFirst()
            .orElseThrow(()->new IllegalArgumentException("原 Doris Job 已变化或不存在，请重新加载"));
    }
    /** 确认没有活动 Task，避免立即执行与既有运行冲突。 */
    private void idle(DorisGateway.NativeJob job){
        require(doris.tasks(job.id()).stream().noneMatch(t->Set.of("RUNNING","PENDING","QUEUED").contains(JdbcDorisGateway.field(t,"Status"))),"Job 已有运行中的 Task，请结束后再立即执行");
    }
    /** 协调原调度并提交一次保存的 INSERT；提交前登记意图，结果未知时等待核对。 */
    private void execute(String id){
        Operation op=store.operation(id);store.updateOperation(id,"RUNNING",null,op.payload());
        try{
            Job job=store.jobSummary(op.jobId());Version version=current(job);require(version.id().equals(op.payload().get("versionId")),"生效版本已变化，SQL 未提交");
            var source=remote(op);idle(source);
            if("RUNNING".equals(source.status())){
                op.payload().put("sourcePaused",true);store.updateOperation(id,"RUNNING",null,op.payload());doris.action(source,"PAUSE");
            }
            idle(source);
            store.step(id,"EXECUTE_SQL",op.payload().get("sql").toString(),"RUNNING",null);
            op.payload().put("submitted",true);store.updateOperation(id,"RUNNING",null,op.payload());
            doris.write(op.payload().get("sql").toString());complete(op,"SUCCEEDED",null);
        }catch(Exception e){
            String error=JdbcDorisGateway.redact(e.getMessage());
            if(e instanceof JdbcDorisGateway.RemoteError r){op.payload().put("errorCode",r.code);op.payload().put("sqlState",r.sqlState);}
            boolean uncertain=Boolean.TRUE.equals(op.payload().get("submitted"))&&(!(e instanceof JdbcDorisGateway.RemoteError r)||r.uncertain());
            if(uncertain){store.step(id,"EXECUTE_SQL",null,"PENDING_CONFIRMATION",error);store.updateOperation(id,"RUNNING","提交结果暂未确认，将按 Label 查询；不会重复提交 SQL。"+error,op.payload());}
            /** 记录立即执行结果和错误证据，并处理原调度恢复。 */
            else complete(op,"FAILED",error);
        }finally{restore(store.operation(id));}
    }
    /** 记录立即执行结果和错误证据，并处理原调度恢复。 */
    private void complete(Operation op,String status,String error){
        if(Boolean.TRUE.equals(op.payload().get("submitted")))store.step(op.id(),"EXECUTE_SQL",null,status,error);
        op.payload().remove("refreshError");store.updateOperation(op.id(),status,error,op.payload());
    }
    /** 恢复本次暂时暂停的调度，保留原先已暂停的状态。 */
    private void restore(Operation op){
        if(!Boolean.TRUE.equals(op.payload().get("sourcePaused"))||Set.of("RUNNING","QUEUED","PENDING_CONFIRMATION").contains(op.status()))return;
        try{
            var source=remote(op);
            if("PAUSED".equals(source.status()))doris.action(source,"RESUME");
            else require(Set.of("RUNNING","FINISHED").contains(source.status()),"原调度状态异常，请人工核对");
            op.payload().remove("sourcePaused");op.payload().remove("resumeError");store.updateOperation(op.id(),op.status(),op.error(),op.payload());
        }catch(Exception e){op.payload().put("resumeError",JdbcDorisGateway.redact(e.getMessage()));store.updateOperation(op.id(),op.status(),op.error(),op.payload());}
    }
    /** 按已保存 Label 核对执行状态，不因重启或超时直接重发 INSERT。 */
    public synchronized Operation refresh(String id){
        Operation op=store.operation(id);require("MANUAL_RUN".equals(op.type()),"不是立即执行记录");
        if(active.contains(id)||!refreshing.add(id))return op;
        try{
            op=store.operation(id);
            if(Set.of("RUNNING","QUEUED","PENDING_CONFIRMATION").contains(op.status())){
                if(!Boolean.TRUE.equals(op.payload().get("submitted")))complete(op,"FAILED","服务中断，SQL 未标记为已提交；未自动重发，请重新确认执行");
                else {
                    var result=doris.writeStatus(op.target(),op.payload().get("label").toString());
                    if(Set.of("SUCCEEDED","FAILED").contains(result.status())){
                        if(result.code()!=null)op.payload().put("errorCode",result.code());if(result.sqlState()!=null)op.payload().put("sqlState",result.sqlState());
                        complete(op,result.status(),result.error());
                    }else store.updateOperation(id,"RUNNING",result.error(),op.payload());
                }
            }
        }catch(Exception e){op.payload().put("refreshError",JdbcDorisGateway.redact(e.getMessage()));store.updateOperation(id,op.status(),op.error(),op.payload());}
        finally{try{restore(store.operation(id));}finally{refreshing.remove(id);}}
        return store.operation(id);
    }
    /** 定期或读取记录时跟踪尚未确认完成的立即执行请求。 */
    @Scheduled(fixedDelay=30,initialDelay=5,timeUnit=TimeUnit.SECONDS)
    public void refreshPending(){
        for(Operation op:store.trackedManualRuns())if("MANUAL_RUN".equals(op.type())&&(Set.of("RUNNING","QUEUED","PENDING_CONFIRMATION").contains(op.status())||Boolean.TRUE.equals(op.payload().get("sourcePaused"))))refresh(op.id());
    }
    /** 关闭立即执行的后台线程池。 */
    @PreDestroy public void close(){worker.shutdownNow();}
}
