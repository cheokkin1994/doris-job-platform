package com.dorisjobs.metric;

import com.dorisjobs.DatasetService;
import com.dorisjobs.ListPage;
import com.dorisjobs.PlatformStore;

import static com.dorisjobs.metric.MetricDraftController.*;
import static com.dorisjobs.sql.SqlPolicy.require;
import java.security.Principal;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/metrics")
public class MetricReleases {
    private final MetricGraph graph;
    private final JdbcTemplate db;
    private final MetricDraftController drafts;
    private final MetricTrialController trials;
    private final DatasetService datasets;
    private final TransactionTemplate tx;

    public MetricReleases(MetricGraph graph, JdbcTemplate db, MetricDraftController drafts,
                          MetricTrialController trials, DatasetService datasets, TransactionTemplate tx){
        this.graph=graph;
        this.db=db;
        this.drafts=drafts;
        this.trials=trials;
        this.datasets=datasets;
        this.tx=tx;
    }

    public record Release(Draft snapshot,String actor,String at,String note,com.fasterxml.jackson.databind.JsonNode context) {}
    public record Impact(String code,String name,String owner,int version,long revision,boolean draft,List<String> path) {}
    public record Preview(Draft candidate,List<Impact> affected,Map<String,Integer> upstream,String hash) {}
    public record Publish(long revision,String hash,boolean verified,boolean confirmed,String note,String requestKey) {}
    public record Disable(long revision,String hash,boolean confirmed) {}
    private record Plan(Preview preview,Map<String,Draft> live,List<Draft> targets,Map<String,Long> datasets) {}
    private static class Conflict extends RuntimeException { Conflict(String message){super(message);} }
    @ExceptionHandler(Conflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String,String> conflict(Conflict e){return Map.of("message",e.getMessage());}

    @GetMapping("/catalog")
    public Collection<Draft> catalog(){return graph.active().values();}

    @GetMapping("/{key}/versions")
    public List<Release> versions(@PathVariable String key){
        return db.query("""
                SELECT snapshot_json,published_by,published_at,publish_note,dataset_json
                FROM metric_release WHERE metric_id=? ORDER BY version_no DESC
                """,(rs,i)->new Release(graph.decode(rs.getString(1)),rs.getString(2),
                rs.getTimestamp(3).toInstant().toString(),rs.getString(4),graph.context(rs.getString(5))),id(key));
    }

    @GetMapping("/{key}/events")
    public List<Map<String,Object>> events(@PathVariable String key){
        return events(key,"");
    }

    @GetMapping("/{key}/events/page")
    public ListPage<Map<String,Object>> eventPage(@PathVariable String key, @RequestParam int page) {
        return new ListPage<>(events(key,ListPage.limit(page)),
                ListPage.count(db,"FROM metric_event WHERE metric_id=?",List.of(id(key))));
    }

    private List<Map<String,Object>> events(String key, String limit) {
        return db.query("""
                SELECT version_no,action_name,actor,created_at FROM metric_event WHERE metric_id=? ORDER BY id DESC
                """ + limit,(rs,i)->Map.of("version",rs.getInt(1),"action",rs.getString(2),"actor",rs.getString(3),
                "at",rs.getTimestamp(4).toInstant().toString()),id(key));
    }

    private Plan plan(String key,boolean disable){
        var draft=drafts.get(key);
        var live=graph.active();
        if(disable)require(live.containsKey(key),"指标已停用或尚未发布");
        else {
            if(!draft.dirty())throw new Conflict("当前版本已发布，请刷新并编辑草稿");
            if(draft.stale() && draft.datasetId()!=null && db.queryForList(
                    "SELECT id FROM metric_dataset WHERE id=? AND deleted_at IS NULL",id(draft.datasetId())).isEmpty())
                throw new Conflict("原数据集已删除，请编辑指标，重新选择数据集并保存草稿");
            require(!draft.stale(),"请先核对主题域及数据集并重新保存草稿");
        }
        var root=disable?live.get(key):new Draft(key,draft.code(),draft.name(),draft.domainId(),draft.datasetId(),
                draft.datasetRevision(),draft.revision(),draft.updatedAt(),false,draft.config(),
                draft.tagIds().stream().sorted().toList(),draft.publishedVersion()+1,false,true);
        live.put(key,root);
        Map<String,List<Draft>> reverse=new HashMap<>();
        for(var node:live.values())
            for(String dep:MetricGraph.dependencies(node)) reverse.computeIfAbsent(dep,k->new ArrayList<>()).add(node);
        for(var node:drafts.list()) if(node.dirty() && !node.id().equals(key))
            for(String dep:MetricGraph.dependencies(node)) reverse.computeIfAbsent(dep,k->new ArrayList<>()).add(node);
        var affected=new ArrayList<Impact>();
        var targets=new LinkedHashMap<String,Draft>();
        targets.put(key,root);
        walk(root,reverse,List.of(root.code()),affected,targets);
        Map<String,Integer> upstream=new TreeMap<>();
        Map<String,Long> revisions=new TreeMap<>();
        if(!disable)for(var target:targets.values()){
            var deps=MetricGraph.upstream(target,live);
            if(target.config().derived())require(MetricGraph.common(deps).containsAll(target.config().dimensions()),
                    "共同维度变化，请先调整 "+target.code()+" 的分组设置");
            for(var dep:deps)upstream.put(dep.code(),dep.publishedVersion());
            for(var dep:deps.isEmpty()?List.of(target):deps)
                if(!dep.config().derived())revisions.computeIfAbsent(dep.datasetId(),k->datasets.get(k).config().revision());
        }
        if(!disable && root.datasetId()!=null && revisions.get(root.datasetId())!=root.datasetRevision())
            throw new Conflict("数据集已变更，请重新保存草稿");
        var hash=HexFormat.of().formatHex(PlatformStore.hash(graph.json(List.of(disable,key,draft.revision(),
                root.publishedVersion(),affected,upstream,revisions))));
        return new Plan(new Preview(root,affected,upstream,hash),live,List.copyOf(targets.values()),revisions);
    }

    private void walk(Draft parent,Map<String,List<Draft>> reverse,List<String> path,List<Impact> impacts,
                      Map<String,Draft> targets){
        for(var next:reverse.getOrDefault(parent.id(),List.of())){
            require(!path.contains(next.code()),"循环引用："+String.join(" → ",path)+" → "+next.code());
            require(impacts.size()<1000 && path.size()<16,"依赖路径过多或过深");
            var chain=new ArrayList<>(path);
            chain.add(next.code());
            impacts.add(new Impact(next.code(),next.name(),next.config().owner(),next.publishedVersion(),
                    next.revision(),next.dirty(),chain));
            if(!next.dirty()){
                targets.put(next.id(),next);
                walk(next,reverse,chain,impacts,targets);
            }
        }
    }
    private Plan checked(String key){
        var plan=plan(key,false);
        for(var target:plan.targets()){
            try{
                trials.evaluate(target,plan.live(),new MetricTrialController.Trial(target.revision(),List.of(),null,null),false);
            }catch(RuntimeException e){
                String path=plan.preview().affected().stream().filter(i->!i.draft() && i.code().equals(target.code()))
                        .map(i->String.join(" → ",i.path())).findFirst().orElse(target.code());
                throw new IllegalArgumentException(path+" 校验失败："+e.getMessage(),e);
            }
        }
        return plan;
    }
    @GetMapping("/{key}/impact")
    public Preview preview(@PathVariable String key,@RequestParam(defaultValue="false") boolean disable){
        return (disable?plan(key,true):checked(key)).preview();
    }

    private Draft replay(long metric,Publish input){
        var previous=db.query("SELECT snapshot_json,publish_note FROM metric_release WHERE metric_id=? AND request_key=?",
                (rs,i)->{
                    var d=graph.decode(rs.getString(1));
                    if(d.revision()!=input.revision() || !rs.getString(2).equals(input.note().strip()))
                        throw new Conflict("重复请求的内容不一致");
                    return d;
                },metric,input.requestKey());
        return previous.isEmpty()?null:previous.getFirst();
    }
    private void verify(Plan plan,long revision,String hash){
        if(!plan.preview().hash().equals(hash) || drafts.get(plan.preview().candidate().id()).revision()!=revision)
            throw new Conflict("草稿或影响范围已变更，请刷新并重新确认");
    }
    private void event(long metric,int version,String action,String actor,Object details){
        db.update("INSERT INTO metric_event(metric_id,version_no,action_name,actor,details) VALUES(?,?,?,?,?)",
                metric,version,action,actor,graph.json(details));
    }
    @PostMapping("/{key}/publish")
    public Draft publish(@PathVariable String key,@RequestBody Publish input,Principal user){
        long metric=id(key);
        require(input.verified() && input.confirmed(),"请确认已完成验算并核对影响范围");
        String note=MetricRules.text(input.note(),500,"发布说明");
        require(input.requestKey()!=null && input.requestKey().matches("[a-zA-Z0-9-]{1,36}"),"缺少发布请求编号");
        var previous=replay(metric,input);
        if(previous!=null)return previous;
        if(drafts.get(key).revision()!=input.revision())throw new Conflict("草稿已变更，请刷新");
        var validated=checked(key);
        verify(validated,input.revision(),input.hash());
        String actor=user==null?"demo":user.getName();
        return tx.execute(status->{
            graph.lock();
            var replayed=replay(metric,input);
            if(replayed!=null)return replayed;
            var candidate=validated.preview().candidate();
            require(!db.queryForList("SELECT id FROM metric_domain WHERE id=? AND enabled=TRUE FOR UPDATE",
                    id(candidate.domainId())).isEmpty(),"主题域已停用");
            // Locking reads see the current revision even under MySQL REPEATABLE READ.
            for(var dataset:validated.datasets().entrySet()){
                var revision=db.queryForList("SELECT revision FROM metric_dataset WHERE id=? AND deleted_at IS NULL FOR UPDATE",
                        Long.class,id(dataset.getKey()));
                if(revision.isEmpty() || !dataset.getValue().equals(revision.getFirst()))throw new Conflict("数据集已变更，请重新核对影响范围");
            }
            var plan=plan(key,false);
            verify(plan,input.revision(),input.hash());
            var d=plan.preview().candidate();
            int version=d.publishedVersion();
            var context=new LinkedHashMap<String,Object>();
            var dependencies=new LinkedHashMap<String,Object>();
            for(var dep:MetricGraph.upstream(d,plan.live()))
                dependencies.put(dep.id(),Map.of("code",dep.code(),"name",dep.name(),"version",dep.publishedVersion()));
            context.put("upstream",dependencies);
            context.put("domain",db.queryForObject("SELECT name FROM metric_domain WHERE id=?",String.class,id(d.domainId())));
            context.put("tags",db.queryForList("""
                    SELECT tag_name FROM tag_definition t JOIN metric_tag m ON t.tag_id=m.tag_id
                    WHERE m.metric_id=? ORDER BY t.tag_id
                    """,String.class,metric));
            if(d.datasetId()!=null)context.put("dataset",datasets.get(d.datasetId()));
            context.put("impact",plan.preview().affected());
            db.update("""
                    INSERT INTO metric_release(metric_id,version_no,draft_revision,request_key,snapshot_json,dataset_json,published_by,publish_note)
                    VALUES(?,?,?,?,?,?,?,?)
                    """,metric,version,d.revision(),input.requestKey(),graph.json(d),graph.json(context),actor,note);
            if(version>1){
                clearLive(metric);
                db.update("""
                        UPDATE metric_current SET version_no=?,clean_revision=?,code=?,domain_id=?,name=?,enabled=TRUE WHERE metric_id=?
                        """,version,d.revision()+1,d.code(),id(d.domainId()),d.name(),metric);
            }else db.update("""
                    INSERT INTO metric_current(metric_id,version_no,clean_revision,code,domain_id,name) VALUES(?,?,?,?,?,?)
                    """,metric,version,d.revision()+1,d.code(),id(d.domainId()),d.name());
            db.update("INSERT INTO metric_live_tag SELECT metric_id,tag_id FROM metric_tag WHERE metric_id=?",metric);
            db.update("DELETE FROM metric_dataset_usage WHERE metric_code=? AND version_label='DRAFT'",d.code());
            if(d.datasetId()!=null){
                var refs=new MetricRules().validate(d.config(),datasets.get(d.datasetId()));
                db.batchUpdate("""
                        INSERT INTO metric_dataset_usage(dataset_id,metric_code,metric_name,version_label,live,column_name,usage_kind)
                        VALUES(?,?,?,?,TRUE,?,?)
                        """,refs.stream().map(r->new Object[]{id(d.datasetId()),d.code(),d.name(),"V"+version,r.column(),r.kind()}).toList());
            }
            advance(metric,actor);
            event(metric,version,"发布",actor,plan.preview());
            return d;
        });
    }
    private void clearLive(long metric){
        db.update("DELETE FROM metric_live_tag WHERE metric_id=?",metric);
        db.update("DELETE FROM metric_dataset_usage WHERE live=TRUE AND metric_code=(SELECT code FROM metric_current WHERE metric_id=?)",metric);
    }
    private void advance(long metric,String actor){
        db.update("UPDATE metric_definition SET revision=revision+1,updated_at=CURRENT_TIMESTAMP(6),updated_by=? WHERE id=?",actor,metric);
    }
    @PostMapping("/{key}/disable")
    public void disable(@PathVariable String key,@RequestBody Disable input,Principal user){
        require(input.confirmed(),"请确认停用影响");
        long metric=id(key);
        String actor=user==null?"demo":user.getName();
        tx.executeWithoutResult(status->{
            graph.lock();
            var plan=plan(key,true);
            verify(plan,input.revision(),input.hash());
            var blockers=plan.preview().affected().stream().filter(i->!i.draft()).map(Impact::code).distinct().toList();
            if(!blockers.isEmpty())throw new Conflict("请先停用或调整下游指标："+String.join("、",blockers));
            clearLive(metric);
            db.update("UPDATE metric_current SET enabled=FALSE WHERE metric_id=?",metric);
            advance(metric,actor);
            event(metric,plan.preview().candidate().publishedVersion(),"停用",actor,plan.preview());
        });
    }
}
