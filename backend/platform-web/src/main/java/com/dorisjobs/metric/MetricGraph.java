package com.dorisjobs.metric;

import static com.dorisjobs.sql.SqlPolicy.require;
import static com.dorisjobs.metric.MetricDraftController.*;
import static com.dorisjobs.metric.MetricRules.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public final class MetricGraph {
    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    MetricGraph(JdbcTemplate db,ObjectMapper mapper){this.db=db;this.mapper=mapper;}

    public void lock(){ db.queryForObject("SELECT id FROM metric_graph_lock WHERE id=1 FOR UPDATE",Integer.class); }
    String json(Object value) {
        try{return mapper.writeValueAsString(value);}
        catch(JsonProcessingException e){throw new IllegalArgumentException("指标快照格式错误",e);}
    }
    com.fasterxml.jackson.databind.JsonNode context(String json){
        try{return mapper.readTree(json);}
        catch(JsonProcessingException e){throw new IllegalStateException("版本上下文读取失败",e);}
    }
    Draft decode(String text) {
        try{return mapper.readValue(text,Draft.class);}
        catch(JsonProcessingException e){throw new IllegalStateException("无法读取发布快照",e);}
    }
    Draft snapshot(long metric,int version){
        var rows=db.query("SELECT snapshot_json FROM metric_release WHERE metric_id=? AND version_no=?",
                (rs,i)->decode(rs.getString(1)),metric,version);
        require(!rows.isEmpty(),"发布版本不存在");
        return rows.getFirst();
    }
    public Map<String,Draft> active(){
        Map<String,Draft> result=new LinkedHashMap<>();
        db.query("""
                SELECT r.snapshot_json FROM metric_current c JOIN metric_release r
                ON r.metric_id=c.metric_id AND r.version_no=c.version_no WHERE c.enabled=TRUE ORDER BY c.metric_id
                """,(org.springframework.jdbc.core.RowCallbackHandler)rs->{
            var d=decode(rs.getString(1));
            result.put(d.id(),d);
        });
        return result;
    }
    static Collection<String> dependencies(Draft d){
        return d.config().derived()?d.config().bindings().values():List.of();
    }
    static List<Draft> upstream(Draft root,Map<String,Draft> live){
        Map<String,Draft> found=new LinkedHashMap<>();
        visit(root,live,new HashSet<>(),found);
        found.remove(root.id());
        return List.copyOf(found.values());
    }
    private static void visit(Draft node,Map<String,Draft> live,Set<String> stack,Map<String,Draft> found){
        if(found.containsKey(node.id()))return;
        require(stack.add(node.id()),"循环引用："+node.code());
        require(stack.size()<=16 && found.size()<64,"依赖层级超过 16 或指标数量超过 64");
        for(String key:dependencies(node)){
            Draft next=live.get(key);
            require(next!=null,"上游指标已停用或不存在，编号 "+key);
            visit(next,live,stack,found);
        }
        stack.remove(node.id());
        found.put(node.id(),node);
    }
    static List<String> common(List<Draft> upstream){
        Set<String> common=null;
        Set<String> sources=new HashSet<>();
        for(var d:upstream){
            if(!d.config().derived())sources.add(d.datasetId());
            if(common==null)common=new LinkedHashSet<>(d.config().dimensions());
            else common.retainAll(d.config().dimensions());
        }
        return sources.size()==1 && common!=null ? List.copyOf(common) : List.of();
    }
    Config derive(Long key, Config c){
        metadata(c);
        var live=active();
        Map<String,String> ids=new TreeMap<>();
        var codes=new HashMap<String,String>();
        for(var node:live.values())codes.put(node.code(),node.id());
        String formula=c.calculation().expression();
        MetricFormula.compile(formula,code->{
            String match=codes.get(code);
            require(match!=null,"请选择已发布指标 "+code);
            if(c.bindings()!=null && c.bindings().containsKey(code))
                require(match.equals(c.bindings().get(code)),"上游编码已变更，请重新选择 "+code);
            ids.put(code,match);
            return "1";
        });
        require(!ids.isEmpty(),"公式至少引用一个已发布指标");
        var bound=new Config(c.definition(),c.department(),c.owner(),c.techOwner(),c.unit(),c.digits(),
                new Calculation("DERIVED",null,null,formula),null,List.of(),List.of(),null,ids);
        var node=new Draft(String.valueOf(key),"当前指标","",null,null,0,0,"",false,bound,List.of(),0,true,false);
        var dims=common(upstream(node,live));
        if(c.dimensions()!=null){
            require(dims.containsAll(c.dimensions()),"请重新核对上游共同维度");
            dims=dims.stream().filter(c.dimensions()::contains).toList();
        }
        return new Config(c.definition(),c.department(),c.owner(),c.techOwner(),c.unit(),c.digits(),
                bound.calculation(),null,dims,List.of(),null,ids);
    }
}
