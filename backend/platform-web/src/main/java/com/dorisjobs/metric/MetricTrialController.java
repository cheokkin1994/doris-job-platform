package com.dorisjobs.metric;

import com.dorisjobs.DatasetService;
import com.dorisjobs.DatasetSource;
import com.dorisjobs.JdbcDorisGateway;
import com.dorisjobs.PlatformConfig;
import com.dorisjobs.sql.SqlPolicy;

import static com.dorisjobs.sql.SqlPolicy.require;
import static com.dorisjobs.DatasetModels.*;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/metrics/{key}")
public class MetricTrialController {
    private final MetricDraftController metrics;
    private final MetricGraph graph;
    private final DatasetService datasets;
    private final DatasetSource source;
    private final DatasetSource.Reader reader;
    private final SqlPolicy policy;
    private final PlatformConfig config;

    public MetricTrialController(MetricDraftController metrics, DatasetService datasets, DatasetSource source,
                                 DatasetSource.Reader reader, SqlPolicy policy, PlatformConfig config,MetricGraph graph) {
        this.graph=graph;
        this.metrics=metrics;
        this.datasets=datasets;
        this.source=source;
        this.reader=reader;
        this.policy=policy;
        this.config=config;
    }

    public record Trial(Long revision, List<String> groups, Partition partitionOverride, MetricRules.Filter extraFilter,
                        Map<String,Partition> partitions,boolean published) {
        Trial(Long revision,List<String> groups,Partition partitionOverride,MetricRules.Filter extraFilter){
            this(revision,groups,partitionOverride,extraFilter,null,false);
        }
    }
    public record SourceInfo(String id,String code,int version,LocalDate first,LocalDate last) {}
    private record Query(String sql,List<Object> params,LocalDate first,LocalDate last) {}
    public record Result(String sql,List<Object> parameters,LocalDate first,LocalDate last,
                         List<String> columns,List<List<String>> rows,boolean truncated,boolean executed,List<SourceInfo> sources) {}

    @PostMapping("/explain")
    public Result explain(@PathVariable String key,@RequestBody Trial input) { return run(key,input,false); }

    @PostMapping("/trial")
    public Result trial(@PathVariable String key,@RequestBody Trial input) { return run(key,input,true); }

    private Result run(String key,Trial input,boolean execute) {
        Map<String,MetricDraftController.Draft> live=input.published()?graph.active():Map.of();
        var draft=input.published()?live.get(key):metrics.get(key);
        require(draft!=null && Objects.equals(input.revision(),draft.revision()),"指标已变更，请重新打开验算");
        require(input.published() || !draft.stale(),"请核对主题域和数据集并重新保存草稿");
        if(!input.published() && draft.config().derived()) live=graph.active();
        return evaluate(draft,live,input,execute);
    }

    private Query base(MetricDraftController.Draft draft,Trial input,boolean component) {
        var ds=datasets.get(draft.datasetId());
        require(draft.enabled() || ds.config().revision()==draft.datasetRevision(),"数据集已变更，请重新保存草稿");
        var c=draft.config();
        var rules=new MetricRules();
        rules.validate(c,ds);
        var groups=input.groups()==null ? List.<String>of() : input.groups();
        require(groups.size()<=50 && new HashSet<>(groups).size()==groups.size()
                && c.dimensions().containsAll(groups),"分组字段重复、未开放或超过 50 个");
        var dimensions=groups.stream().map(policy::identifier).toList();
        String keys=String.join(", ",dimensions);
        boolean direct=c.calculation().mode().equals("DIRECT");
        var conditions=new ArrayList<String>();
        if(!rules.fixed().isBlank()) conditions.add("("+rules.fixed()+")");
        String extra=rules.extra(input.extraFilter(),c);
        if(!extra.isBlank()) conditions.add("("+extra+")");
        var p=input.partitionOverride()==null ? c.partition() : input.partitionOverride();
        require(Objects.equals(p.column(),ds.config().partition().column()),"不能更换分区字段");
        var inspection=source.inspect(new Request(ds.config().source(),p,null),false);
        require(inspection.hash().equals(ds.config().hash()),"来源表结构已变更，请先在数据集管理中同步");
        if(!"ALL".equals(p.mode())) {
            String col=policy.identifier(p.column());
            if(inspection.first()==null) conditions.add("1=0");
            else if(inspection.last()!=null) conditions.add(col+" BETWEEN "+rules.bind(inspection.first())+" AND "+rules.bind(inspection.last()));
            else conditions.add(col+" = "+rules.bind(inspection.first()));
        }
        String projection=direct && component ? "MIN("+rules.calculation()+")" : rules.calculation();
        var selected=new ArrayList<String>();
        for(int i=0;i<dimensions.size();i++)
            selected.add(dimensions.get(i)+(component?" AS dim_"+i:""));
        String sql="SELECT "+(keys.isEmpty()?"":String.join(", ",selected)+", ")+projection+" AS metric_value"
                +(component ? (direct?", COUNT(*)":", 1")+" AS cardinality_check":"")
                +"\nFROM "+policy.table(ds.config().source())
                +(conditions.isEmpty()?"":"\nWHERE "+String.join("\n  AND ",conditions))
                +((direct && !component) || keys.isEmpty()?"":"\nGROUP BY "+keys);
        return new Query(sql,rules.params(),inspection.first(),inspection.last());
    }

    Result evaluate(MetricDraftController.Draft draft,Map<String,MetricDraftController.Draft> live,Trial input,boolean execute) {
        var groups=input.groups()==null?List.<String>of():input.groups();
        var columns=new ArrayList<>(groups);
        var sources=new ArrayList<SourceInfo>();
        boolean derived=draft.config().derived();
        Query query;
        if(!derived) query=base(draft,input,false);
        else {
            var upstream=MetricGraph.upstream(draft,live);
            require(MetricGraph.common(upstream).containsAll(groups) && draft.config().dimensions().containsAll(groups),
                    "跨数据集仅支持总值，同一数据集须使用共同维度");
            require(input.partitionOverride()==null && input.extraFilter()==null,"请分别设置上游分区");
            var leaves=upstream.stream().filter(d->!d.config().derived()).toList();
            Map<String,String> values=new HashMap<>();
            var params=new ArrayList<Object>();
            var parts=new ArrayList<String>();
            var keys=new ArrayList<String>();
            for(int i=0;i<groups.size();i++)keys.add("dim_"+i);
            String prefix=keys.isEmpty()?"":String.join(", ",keys)+", ";
            var aggregates=new ArrayList<String>();
            // Aggregate each source first. A sparse UNION preserves groups absent from other sources.
            for(var leaf:leaves) {
                var override=input.partitions()==null?null:input.partitions().get(leaf.id());
                var q=base(leaf,new Trial(leaf.revision(),groups,override,null),true);
                sources.add(new SourceInfo(leaf.id(),leaf.code(),leaf.publishedVersion(),q.first(),q.last()));
                params.addAll(q.params());
                String alias="v"+leaf.id();
                values.put(leaf.id(),alias);
                columns.add(leaf.code());
                aggregates.add("MAX("+alias+") AS "+alias);
                var projections=leaves.stream().map(d->(d==leaf?"metric_value":"NULL")+" AS v"+d.id()).toList();
                parts.add("SELECT "+prefix+"cardinality_check, "+String.join(", ",projections)+" FROM ("+q.sql()+") src");
            }
            String sql="SELECT "+prefix+"MAX(cardinality_check) AS row_count, "+String.join(", ",aggregates)
                    +" FROM ("+String.join("\nUNION ALL\n",parts)+") combined"
                    +(keys.isEmpty()?"":" GROUP BY "+String.join(", ",keys));
            query=new Query(layeredSql(draft,upstream,values,sql,keys,columns),params,null,null);
        }
        int limit=Math.max(1,Math.min(200,config.queryMaxRows()));
        String sql=query.sql()+"\nLIMIT "+(limit+1);
        var params=query.params();
        columns.add(draft.name());
        var rows=new ArrayList<List<String>>();
        boolean truncated=false;
        try(Connection conn=reader.openDatasetReader()) {
            try(var explain=prepare(conn,"EXPLAIN "+sql,params);var plan=explain.executeQuery()) {
                require(plan.next(),"数据库未返回执行计划");
            }
            if(execute) {
                try(var stmt=prepare(conn,sql,params)) {
                    stmt.setMaxRows(limit+1);
                    try(var rs=stmt.executeQuery()) {
                        while(rs.next()) {
                            if(rows.size()==limit) { truncated=true; break; }
                            var row=new ArrayList<String>();
                            for(int i=1;i<=columns.size();i++) {
                                if(derived && i==groups.size()+1)
                                    require(rs.getLong(i)<=1,"直接取值指标返回多行，无法确定唯一值");
                                String value=rs.getString(derived && i>groups.size()?i+1:i);
                                row.add(value!=null && value.length()>512?value.substring(0,512)+"…":value);
                            }
                            rows.add(row);
                        }
                    }
                }
            }
        } catch(SQLException ex) { throw new JdbcDorisGateway.RemoteError(ex); }
        return new Result(sql,params,query.first(),query.last(),columns,rows,truncated,execute,sources);
    }

    private String layeredSql(MetricDraftController.Draft root,List<MetricDraftController.Draft> upstream,
                              Map<String,String> aliases,String baseSql,List<String> keys,List<String> columns){
        // Upstream is in dependency order. Siblings share a SELECT and use only earlier aliases.
        var depth=new HashMap<String,Integer>();
        var levels=new TreeMap<Integer,List<String>>();
        var output=new ArrayList<>(keys);
        output.add("row_count");
        for(var node:upstream) if(!node.config().derived()){
            depth.put(node.id(),0);
            output.add(aliases.get(node.id()));
        }
        for(var node:upstream) if(node.config().derived()){
            int level=1+MetricGraph.dependencies(node).stream().mapToInt(depth::get).max().orElseThrow();
            depth.put(node.id(),level);
            String alias="v"+node.id();
            levels.computeIfAbsent(level,k->new ArrayList<>()).add(formula(node,aliases)+" AS "+alias);
            aliases.put(node.id(),alias);
            // Keep the original result order even when the traversal crosses branches of unequal depth.
            columns.add(node.code());
            output.add(alias);
        }
        String previous="metric_base";
        var sql=new StringBuilder("WITH metric_base AS (\n").append(baseSql.indent(2)).append(")");
        for(var layer:levels.entrySet()){
            String name="metric_level_"+layer.getKey();
            sql.append(",\n").append(name).append(" AS (\n  SELECT stage.*,\n    ")
                    .append(String.join(",\n    ",layer.getValue()))
                    .append("\n  FROM ").append(previous).append(" stage\n)");
            previous=name;
        }
        output.add(formula(root,aliases)+" AS final_value");
        return sql.append("\nSELECT ").append(String.join(", ",output))
                .append("\nFROM ").append(previous).toString();
    }

    private String formula(MetricDraftController.Draft d,Map<String,String> values){
        return MetricFormula.compile(d.config().calculation().expression(),code->{
            String alias=values.get(d.config().bindings().get(code));
            require(alias!=null,"缺少引用 "+code);
            return alias;
        });
    }

    private PreparedStatement prepare(Connection conn,String sql,List<Object> args) throws SQLException {
        PreparedStatement stmt=conn.prepareStatement(sql);
        try {
            stmt.setQueryTimeout(Math.max(1,config.queryTimeoutSeconds()));
            for(int i=0;i<args.size();i++) {
                Object value=args.get(i);
                if(value instanceof LocalDate date) stmt.setDate(i+1,java.sql.Date.valueOf(date));
                else stmt.setObject(i+1,value);
            }
            return stmt;
        } catch(SQLException ex) {
            stmt.close();
            throw ex;
        }
    }
}
