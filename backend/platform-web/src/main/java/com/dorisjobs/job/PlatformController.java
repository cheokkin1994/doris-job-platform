package com.dorisjobs.job;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.ListPage;
import com.dorisjobs.PlatformConfig;
import com.dorisjobs.PlatformStore;

import static com.dorisjobs.model.Models.*;
import java.security.Principal;
import java.util.*;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class PlatformController {
    private final DailyOverviewService overview;private final BatchBackfillService batchBackfill;private final ManualRunService manualRuns;private final JobRetryService jobRetries;private final PlatformService service;private final PlatformStore store;private final QueryService queries;private final DorisGateway doris;private final PlatformConfig config;
    /** 注入所需依赖，初始化本组件使用的执行资源和配置。 */
    public PlatformController(PlatformService service,PlatformStore store,QueryService queries,DorisGateway doris,PlatformConfig config,JobRetryService jobRetries,ManualRunService manualRuns,DailyOverviewService overview,BatchBackfillService batchBackfill){this.overview=overview;this.batchBackfill=batchBackfill;this.manualRuns=manualRuns;this.jobRetries=jobRetries;this.service=service;this.store=store;this.queries=queries;this.doris=doris;this.config=config;}
    /** 取得当前登录操作者，免登录本地演示使用默认身份。 */
    private String actor(Principal principal){return principal==null?"local-developer":principal.getName();}
    /** 返回服务存活状态，不代表已完成数据库连通性检测。 */
    @GetMapping("/health") public Map<String,Object> health(){return Map.of("status","UP");}
    /** 提供登录表单所需的 CSRF 参数名与令牌。 */
    @GetMapping("/login-csrf") public Map<String,String> loginCsrf(CsrfToken csrf){return Map.of("parameter",csrf.getParameterName(),"token",csrf.getToken());}
    /** 返回当前模式、用户、时区及后续请求使用的 CSRF 信息，不返回密码。 */
    @GetMapping("/session") public Map<String,Object> session(CsrfToken csrf,Principal principal){return Map.of("mode",config.mode(),"timezone","Asia/Shanghai","user",actor(principal),"csrfHeader",csrf.getHeaderName(),"csrfToken",csrf.getToken(),"sampleSql",config.demo()?PlatformService.SAMPLE_SQL:"SELECT 1 AS connection_test;");}
    /** 返回 Doris 当前账号可浏览的数据库。 */
    @GetMapping("/databases") public List<String> databases(){return doris.databases();}
    /** 返回可浏览的 Doris 表及字段。 */
    @GetMapping("/tables") public List<TableInfo> tables(){return doris.tables();}
    /** 返回平台任务，按请求参数决定是否核对远端状态。 */
    @GetMapping("/jobs") public Map<String,Object> jobs(@RequestParam(defaultValue="false") boolean reload){return service.jobs(reload);}
    /** 读取指定平台任务及版本信息。 */
    @GetMapping("/jobs/{id}") public Job job(@PathVariable String id){return store.job(id);}
    /** 接收编辑配置并委托保存验证草稿，不直接发布调度。 */
    @PostMapping("/jobs/validate") public Validation validate(@RequestBody Draft draft,Principal principal){return service.validate(draft,actor(principal));}
    /** 接收确认后的版本发布请求，返回操作记录以供跟踪。 */
    @PostMapping("/jobs/publish") public Operation publish(@RequestBody Publish request,Principal principal){return service.publish(request,actor(principal));}
    /** 接收暂停、恢复或删除 Job 的管理请求。 */
    @PostMapping("/jobs/{id}/actions") public Operation action(@PathVariable String id,@RequestBody Action request,Principal principal){return service.action(id,request,actor(principal));}
    /** 为当前操作者生成立即执行 SQL 的确认预览。 */
    @PostMapping("/jobs/{id}/run-preview") public ManualRunPreview manualPreview(@PathVariable String id,Principal principal){return manualRuns.preview(id,actor(principal));}
    /** 提交已确认的立即执行预览，不接受客户端任意替换 SQL。 */
    @PostMapping("/jobs/{id}/run") public Operation manualRun(@PathVariable String id,@RequestBody ManualRunSubmit request,Principal principal){return manualRuns.submit(id,request,actor(principal));}
    /** 保存任务当前标签，不走版本发布流程。 */
    @PutMapping("/jobs/{id}/description") public Operation saveJobDescription(@PathVariable String id,@RequestBody JobDescription request,Principal principal){return service.saveDescription(id,request,actor(principal));}
    @PutMapping("/jobs/{id}/tags") public Operation saveJobTags(@PathVariable String id,@RequestBody JobTags request,Principal principal){return service.saveTags(id,request,actor(principal));}
    public record QueryRequest(String sql,String versionId,String token){}
    /** 启动只读查询或读取指定查询的状态与结果。 */
    @PostMapping("/queries") public QueryService.Query query(@RequestBody QueryRequest request){return queries.start(request.sql(),request.versionId(),request.token());}
    /** 启动只读查询或读取指定查询的状态与结果。 */
    @GetMapping("/queries/{id}") public QueryService.Query query(@PathVariable String id){return queries.get(id);}
    /** 请求取消只读查询，并返回取消状态。 */
    @DeleteMapping("/queries/{id}") public Map<String,Object> cancel(@PathVariable String id){queries.cancel(id);return Map.of("status","CANCELLED");}
    /** 读取平台标签列表。 */
    @GetMapping("/tags/options") public List<Tag> options() { return store.tags(); }
    @GetMapping("/tags/page")
    public ListPage<TagInfo> tagPage(@RequestParam int page, @RequestParam(defaultValue="") String search,
            @RequestParam(required=false) TagScope scope) {
        return store.tagPage(page,search,scope);
    }
    @GetMapping("/tags") public List<TagInfo> tags(){return store.tagInfo();}
    public record TagRequest(String name,boolean enabled,TagScope scope){}
    /** 校验并新增标签。 */
    @PostMapping("/tags") public Tag createTag(@RequestBody TagRequest request){return store.saveTag(null,request.name(),request.enabled(),request.scope());}
    /** 更新标签名称及启停状态。 */
    @PutMapping("/tags/{id}") public Tag updateTag(@PathVariable String id,@RequestBody TagRequest request){return store.saveTag(id,request.name(),request.enabled(),request.scope());}
    /** 删除标签并解除当前关联，历史标签快照保留。 */
    @DeleteMapping("/tags/{id}") public Map<String,Object> deleteTag(@PathVariable String id){store.deleteTag(id);return Map.of("deleted",true);}
    /** 读取引用指定标签且尚未删除的 Job。 */
    @GetMapping("/tags/{id}/jobs") public List<Job> references(@PathVariable String id){return store.jobs().stream().filter(j->!"DELETED".equals(j.status())&&j.tags().stream().anyMatch(t->t.id().equals(id))).toList();}
    /** 读取指定上海业务日的历史统计快照，默认本日。 */
    @GetMapping("/overview") public Map<String,Object> overview(@RequestParam(required=false) java.time.LocalDate date){return overview.history(date==null?java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")):date);}
    /** 立即采集并保存本日统计快照。 */
    @PostMapping("/overview/refresh") public Map<String,Object> refreshOverview(){var saved=overview.capture();return Map.of("id",saved.get("id"),"date",saved.get("date"));}
    /** 按指定已发布版本返回日期模板建议。 */
    @GetMapping("/jobs/{id}/backfill-template") public Map<String,String> backfillTemplate(@PathVariable String id,@RequestParam int version){return batchBackfill.template(id,version);}
    /** 生成多 Job 回填预览，绑定当前操作者并收集校验问题。 */
    @PostMapping("/backfills/batch-preview") public Object batchPreview(@RequestBody BatchBackfill request,Principal principal,@RequestParam(defaultValue="false")boolean compact){var preview=batchBackfill.preview(request,actor(principal));return compact?batchBackfill.compact(preview):preview;}
    @PostMapping("/backfills/batch-preview/start") public Map<String,Object> startBatchPreview(@RequestBody BatchBackfill request,Principal principal){return batchBackfill.startPreview(request,actor(principal));}
    @GetMapping("/backfills/batch-preview/progress/{id}") public Map<String,Object> batchPreviewProgress(@PathVariable String id,Principal principal){return batchBackfill.previewProgress(id,actor(principal));}
    @GetMapping("/backfills/batch-preview/{token}/step") public Map<String,Object> previewStep(@PathVariable String token,@RequestParam String jobId,@RequestParam String date,Principal principal){return batchBackfill.previewStep(token,actor(principal),jobId,date);}
    /** 接收多 Job 预览确认并返回各子回填请求。 */
    @PostMapping("/backfills/batch") public List<Operation> batchBackfill(@RequestBody BatchBackfillSubmit request,Principal principal){return batchBackfill.submit(request,actor(principal));}
    /** 生成单 Job 回填 SQL 与结构准备计划，不执行写入。 */
    @PostMapping("/backfills/preview") public BackfillPreview preview(@RequestBody Backfill request){return service.preview(request);}
    /** 接收单 Job 回填确认并登记异步操作。 */
    @PostMapping("/backfills") public Operation backfill(@RequestBody BackfillSubmit request,Principal principal){return service.submitBackfill(request,actor(principal));}
    /** 仅为本地 demo 创建失败重试样例。 */
    @PostMapping("/demo/backfill-retry-example") public Operation demoRetryExample(Principal principal){return service.createDemoRetryExample(actor(principal));}
    /** 读取已保存的平台操作历史。 */
    @GetMapping("/operations") public List<Operation> operations(){return store.operations();}
    /** 按操作类型路由进度核对，并返回操作及步骤证据。 */
    @GetMapping("/operations/{id}") public Map<String,Object> operation(@PathVariable String id,@RequestParam(defaultValue="false") boolean reload){return Map.of("operation",reload&&"MANUAL_RUN".equals(store.operation(id).type())?manualRuns.refresh(id):reload&&"TASK_RETRY".equals(store.operation(id).type())?jobRetries.refresh(id):service.operation(id,reload),"steps",store.steps(id));}
    @PostMapping("/operations/{id}/refresh") public Map<String,Object> refreshOperation(@PathVariable String id){operation(id,true);return Map.of("status",store.operation(id).status());}
    /** 按类型停止后续 Job 重跑或回填下发。 */
    @PostMapping("/operations/{id}/stop") public Operation stop(@PathVariable String id){return "TASK_RETRY".equals(store.operation(id).type())?jobRetries.stop(id):service.stopBackfill(id);}
    /** 提交失败回填日期的重试请求。 */
    @PostMapping("/operations/{id}/retry") public Operation retry(@PathVariable String id,@RequestBody(required=false) BackfillRetry request){return service.retry(id,request);}
    /** 核对远端状态，确认结果未知的发布或管理操作。 */
    @PostMapping("/operations/{id}/reconcile") public Operation reconcile(@PathVariable String id){return service.reconcile(id);}
    /** 更新未完成立即执行进度，并汇总操作与 Task 运行记录。 */
    @GetMapping("/runs") public Map<String,Object> runs(@RequestParam(defaultValue="false") boolean reload){manualRuns.refreshPending();return service.runs(reload);}
}
