package com.dorisjobs.job;

import com.dorisjobs.doris.DorisGateway;
import com.dorisjobs.JdbcDorisGateway;
import com.dorisjobs.PlatformStore;
import com.dorisjobs.sql.SqlPolicy;

import static com.dorisjobs.model.Models.*;
import static com.dorisjobs.sql.SqlPolicy.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.stereotype.Service;
import jakarta.annotation.PreDestroy;

@Service
public class QueryService {
    public static class Query {
        public final String id=UUID.randomUUID().toString();
        public final String sql,versionId;
        public final Instant createdAt=Instant.now();
        public volatile String status="RUNNING",error;
        public volatile QueryResult result;
        private volatile Future<?> future;
        Query(String sql,String versionId){this.sql=sql;this.versionId=versionId;}
    }
    private final ConcurrentMap<String,Query> queries=new ConcurrentHashMap<>();
    private final ExecutorService executor=new ThreadPoolExecutor(4,4,0L,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(16));
    private final DorisGateway doris;
    private final SqlPolicy policy;
    private final PlatformStore store;
    /** 注入所需依赖，初始化本组件使用的执行资源和配置。 */
    public QueryService(DorisGateway doris,SqlPolicy policy,PlatformStore store){this.doris=doris;this.policy=policy;this.store=store;}
    /** 校验自助 SQL 或试跑凭证，异步执行只读查询并维护查询状态。 */
    public synchronized Query start(String sql,String versionId,String token){
        queries.entrySet().removeIf(e->e.getValue().createdAt.isBefore(Instant.now().minusSeconds(600))&&!"RUNNING".equals(e.getValue().status));
        require(queries.size()<50,"查询缓存已满，请稍后再试；结果保留 10 分钟");
        if(!blank(versionId)){
            require(Objects.equals(store.validation(versionId).get("token"),token),"验证凭证无效");
            sql=store.version(versionId).definition().computeSql();
        }
        Query q=new Query(policy.select(sql),versionId);queries.put(q.id,q);
        try{q.future=executor.submit(()->{
            try{QueryResult result=doris.query(q.id,q.sql);synchronized(q){if(!"CANCELLED".equals(q.status)){q.result=result;q.status="SUCCEEDED";}}}
            catch(Exception e){synchronized(q){if(!"CANCELLED".equals(q.status)){q.error=JdbcDorisGateway.redact(e.getMessage());q.status="FAILED";}}}
        });}catch(RejectedExecutionException e){queries.remove(q.id);throw new IllegalArgumentException("查询队列已满，请稍后再试");}
        return q;
    }
    /** 读取仍在有效缓存中的查询状态与结果，不存在时提示重新试跑。 */
    public Query get(String id){Query q=queries.get(id);require(q!=null,"查询结果已过期，请重新试跑");return q;}
    /** 标记查询已取消并取消远端 Statement 和后台任务。 */
    public void cancel(String id){Query q=get(id);synchronized(q){if(!"RUNNING".equals(q.status))return;q.status="CANCELLED";q.error="查询已取消";}doris.cancel(id);if(q.future!=null)q.future.cancel(true);}
    /** 发布前确认试跑成功、未过期且对应当前版本的同一条计算 SQL。 */
    public void confirmable(String id,Version version){Query q=get(id);require(q.createdAt.isAfter(Instant.now().minusSeconds(600))&&"SUCCEEDED".equals(q.status)&&Objects.equals(q.versionId,version.id())&&q.sql.equals(version.definition().computeSql()),"请先试跑当前版本，确认有效查询结果后再发布");}
    /** 服务关闭时终止查询执行器并释放线程。 */
    @PreDestroy public void close(){executor.shutdownNow();}
}
