package com.dorisjobs.metric;

import com.dorisjobs.DatasetService;

import static com.dorisjobs.sql.SqlPolicy.require;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.Principal;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/metrics")
public class MetricDraftController {
    private final JdbcTemplate db;
    private final MetricGraph graph;
    private final DatasetService datasets;
    private final ObjectMapper mapper;

    public MetricDraftController(JdbcTemplate db, DatasetService datasets, ObjectMapper mapper,MetricGraph graph) {
        this.graph=graph;
        this.db=db;
        this.datasets=datasets;
        this.mapper=mapper;
    }

    public record Input(String code, String name, String domainId, String datasetId, Long datasetRevision,
                        Long revision, MetricRules.Config config, List<String> tagIds) {}
    public record Draft(String id, String code, String name, String domainId, String datasetId,
                        long datasetRevision, long revision, String updatedAt, boolean stale,
                        MetricRules.Config config, List<String> tagIds, int publishedVersion, boolean dirty, boolean enabled) {}

    static long id(String id) {
        require(id!=null && id.matches("[1-9][0-9]{0,17}"),"无效的记录编号");
        return Long.parseLong(id);
    }

    private List<Draft> read(String clause, Object... args) {
        return db.query("""
                SELECT d.id,d.code,d.name,d.domain_id,v.dataset_id,v.dataset_revision,d.revision,d.updated_at,
                    ((v.dataset_id IS NOT NULL AND (s.deleted_at IS NOT NULL OR v.dataset_revision<>s.revision)) OR NOT t.enabled) AS stale,v.config_json,mt.tag_id,c.version_no,c.clean_revision,c.enabled
                FROM metric_definition d JOIN metric_version v ON v.metric_id=d.id
                LEFT JOIN metric_dataset s ON s.id=v.dataset_id JOIN metric_domain t ON t.id=d.domain_id
                LEFT JOIN metric_current c ON c.metric_id=d.id
                LEFT JOIN metric_tag mt ON mt.metric_id=d.id
                WHERE v.version_label='DRAFT' AND d.deleted_at IS NULL
                """+clause,rs->{
            Map<String,Draft> drafts=new LinkedHashMap<>();
            while(rs.next()) {
                String id=rs.getString(1);
                var draft=drafts.get(id);
                if(draft==null) {
                    try {
                        draft=new Draft(id,rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),
                                rs.getLong(6),rs.getLong(7),rs.getTimestamp(8).toInstant().toString(),rs.getBoolean(9),
                                mapper.readValue(rs.getString(10),MetricRules.Config.class),new ArrayList<>(),
                                rs.getInt(12),rs.getLong(13)!=rs.getLong(7),rs.getBoolean(14));
                    } catch(JsonProcessingException ex) { throw new IllegalStateException("指标配置读取失败",ex); }
                    drafts.put(id,draft);
                }
                if(rs.getString(11)!=null) draft.tagIds().add(rs.getString(11));
            }
            return List.copyOf(drafts.values());
        },args);
    }

    @GetMapping public List<Draft> list() { return read("ORDER BY d.updated_at DESC,d.id DESC"); }

    @GetMapping("/{key}") public Draft get(@PathVariable String key) {
        var rows=read("AND d.id=?",id(key));
        require(!rows.isEmpty(),"草稿不存在，请刷新");
        return rows.getFirst();
    }

    @Transactional
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Draft create(@RequestBody Input input, Principal user) { return save(null,input,user); }

    @Transactional
    @PutMapping("/{key}/draft")
    public Draft update(@PathVariable String key,@RequestBody Input input,Principal user) {
        return save(id(key),input,user);
    }

    private String lock(long key, Long revision) {
        var codes=db.query("SELECT code FROM metric_definition WHERE id=? AND revision=? AND deleted_at IS NULL FOR UPDATE",
                (rs,i)->rs.getString(1),key,revision);
        if(codes.isEmpty()) throw new Conflict("草稿已变更或删除，请返回列表刷新");
        return codes.getFirst();
    }

    private Draft save(Long key, Input input, Principal user) {
        String actor=user==null?"demo":user.getName();
        String code=MetricRules.code(input.code(), "指标编码");
        String name=MetricRules.text(input.name(),128,"指标名称");
        graph.lock();
        long domain=id(input.domainId());
        String oldCode=key==null?null:lock(key,input.revision());
        boolean derived=input.config()!=null && input.config().derived();
        Long dataset=derived?null:id(input.datasetId());
        Long datasetRevision=derived?null:input.datasetRevision();
        if(db.queryForList("SELECT id FROM metric_domain WHERE id=? AND enabled=TRUE FOR UPDATE",domain).isEmpty())
            throw new Conflict("主题域不存在或已停用");
        if(!db.queryForList("""
                SELECT metric_id FROM metric_current
                WHERE metric_id<>? AND (code=? OR (domain_id=? AND name=?)) FOR UPDATE
                """,key==null?0L:key,code,domain,name).isEmpty())
            throw new Conflict("已发布指标仍在使用此编码或主题域内的名称");
        Set<MetricRules.Ref> references=Set.of();
        var config=input.config();
        if(derived) config=graph.derive(key,config);
        else {
            var versions=db.queryForList("SELECT revision FROM metric_dataset WHERE id=? AND deleted_at IS NULL FOR UPDATE",Long.class,dataset);
            if(versions.isEmpty() || !versions.getFirst().equals(datasetRevision))
                throw new Conflict("数据集已变更，请重新打开并核对字段");
            references=new MetricRules().validate(config,datasets.get(input.datasetId()));
        }
        String json=graph.json(config);
        if(key==null) {
            db.update("INSERT INTO metric_definition (code,name,domain_id,updated_by) VALUES (?,?,?,?)",
                    code,name,domain,actor);
            key=db.queryForObject("SELECT id FROM metric_definition WHERE code=?",Long.class,code);
            db.update("""
                    INSERT INTO metric_version(metric_id,version_label,dataset_id,dataset_revision,config_json)
                    VALUES (?,'DRAFT',?,?,?)
                    """,key,dataset,datasetRevision,json);
        } else {
            db.update("""
                    UPDATE metric_definition SET code=?,name=?,domain_id=?,revision=revision+1,
                      updated_by=?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                    """,code,name,domain,actor,key);
            db.update("""
                    UPDATE metric_version SET dataset_id=?,dataset_revision=?,config_json=?
                    WHERE metric_id=? AND version_label='DRAFT'
                    """,dataset,datasetRevision,json,key);
            clearRefs(oldCode);
        }
        if(input.tagIds()!=null) replaceTags(key,input.tagIds());
        if(!references.isEmpty()) db.batchUpdate("""
                INSERT INTO metric_dataset_usage(dataset_id,metric_code,metric_name,version_label,live,column_name,usage_kind)
                VALUES (?,?,?,'DRAFT',FALSE,?,?)
                """,references.stream().map(r->new Object[]{dataset,code,name,r.column(),r.kind()}).toList());
        return get(key.toString());
    }

    private void replaceTags(long metric, List<String> requested) {
        var previous = new HashSet<>(db.queryForList(
                "SELECT tag_id FROM metric_tag WHERE metric_id=?",Long.class,metric));
        var added = new TreeSet<Long>();
        require(new HashSet<>(requested).size()==requested.size(),"请勿重复选择标签");
        for(String value: requested) {
            long tag = id(value);
            if(!previous.remove(tag)) added.add(tag);
        }
        for(long tag: added) {
            var valid = db.queryForList("""
                    SELECT tag_id FROM tag_definition
                    WHERE tag_id=? AND enabled=TRUE AND tag_scope IN ('COMMON','METRIC') FOR UPDATE
                    """,Long.class,tag);
            require(!valid.isEmpty(),"标签已删除、已停用或为 Job 专属，请重新选择");
            db.update("INSERT INTO metric_tag(metric_id,tag_id) VALUES(?,?)",metric,tag);
        }
        for(long tag: previous)
            db.update("DELETE FROM metric_tag WHERE metric_id=? AND tag_id=?",metric,tag);
    }

    private void clearRefs(String code) {
        db.update("DELETE FROM metric_dataset_usage WHERE metric_code=? AND version_label='DRAFT' AND live=FALSE",code);
    }

    @Transactional
    @DeleteMapping("/{key}/draft")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void discard(@PathVariable String key, @RequestParam long revision) {
        graph.lock();
        long metric=id(key);
        String code=lock(metric,revision);
        Draft draft=get(key);
        require(draft.dirty() && (draft.enabled() || draft.publishedVersion()==0),"没有待丢弃的草稿");
        clearRefs(code);
        if(draft.publishedVersion()>0) {
            var saved=graph.snapshot(metric,draft.publishedVersion());
            db.update("""
                    UPDATE metric_definition SET code=?,name=?,domain_id=?,revision=revision+1,
                    updated_at=CURRENT_TIMESTAMP(6) WHERE id=?
                    """,saved.code(),saved.name(),id(saved.domainId()),metric);
            db.update("""
                    UPDATE metric_version SET dataset_id=?,dataset_revision=?,config_json=?
                    WHERE metric_id=? AND version_label='DRAFT'
                    """,saved.datasetId(),saved.datasetId()==null?null:saved.datasetRevision(),graph.json(saved.config()),metric);
            db.update("DELETE FROM metric_tag WHERE metric_id=?",metric);
            db.update("INSERT INTO metric_tag SELECT metric_id,tag_id FROM metric_live_tag WHERE metric_id=?",metric);
            db.update("UPDATE metric_current SET clean_revision=? WHERE metric_id=?",revision+1,metric);
            return;
        }
        db.update("DELETE FROM metric_version WHERE metric_id=? AND version_label='DRAFT'",metric);
        db.update("DELETE FROM metric_definition WHERE id=? AND NOT EXISTS (SELECT 1 FROM metric_version WHERE metric_id=?)",metric,metric);
    }

    @Transactional
    @DeleteMapping("/{key}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String key, @RequestParam long revision, Principal user) {
        graph.lock();
        long metric=id(key);
        lock(metric,revision);
        Draft draft=get(key);
        if(draft.enabled()) throw new Conflict("已发布指标须先停用才能删除");
        if(draft.publishedVersion()==0){
            discard(key,revision);
            return;
        }
        // Resolve by stable ID: names and codes can be changed in a draft.
        var blockers=new LinkedHashSet<String>();
        for(var other:list()) {
            if(other.dirty() && MetricGraph.dependencies(other).contains(draft.id()))
                blockers.add(other.name()+"（"+other.code+" · 草稿）");
        }
        for(var other:graph.active().values()) {
            if(MetricGraph.dependencies(other).contains(draft.id()))
                blockers.add(other.name()+"（"+other.code+" · 已发布）");
        }
        if(!blockers.isEmpty())throw new Conflict("请先解除以下指标的引用："+String.join("、",blockers));

        String actor=user==null?"demo":user.getName();
        db.update("""
                INSERT INTO metric_event(metric_id,version_no,action_name,actor,details)
                VALUES(?,?,'删除',?,?)
                """,metric,draft.publishedVersion(),actor,graph.json(draft));
        clearRefs(draft.code());
        db.update("DELETE FROM metric_tag WHERE metric_id=?",metric);
        db.update("DELETE FROM metric_current WHERE metric_id=? AND enabled=FALSE",metric);
        db.update("""
                UPDATE metric_definition SET deleted_at=CURRENT_TIMESTAMP(6),code=NULL,name=NULL,
                  updated_by=?,updated_at=CURRENT_TIMESTAMP(6),revision=revision+1 WHERE id=?
                """,actor,metric);
    }

    private static class Conflict extends RuntimeException { Conflict(String message){ super(message); } }
    @ExceptionHandler({DuplicateKeyException.class,Conflict.class})
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String,String> conflict(RuntimeException ex) {
        return Map.of("message",ex instanceof Conflict ? ex.getMessage() : "指标编码或主题域内的名称已使用");
    }
}
