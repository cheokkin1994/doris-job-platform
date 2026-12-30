package com.dorisjobs;

import com.dorisjobs.metric.MetricGraph;

import static com.dorisjobs.DatasetModels.*;
import static com.dorisjobs.sql.SqlPolicy.require;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class DatasetService {
    private final JdbcTemplate db;
    private final DatasetSource source;
    private final PlatformStore store;
    private final TransactionTemplate tx;

    private final MetricGraph graph;

    public DatasetService(JdbcTemplate db, DatasetSource source, PlatformStore store, TransactionTemplate tx, MetricGraph graph) {
        this.graph=graph;
        this.db=db;
        this.source=source;
        this.store=store;
        this.tx=tx;
    }

    static class Conflict extends RuntimeException {
        final List<Usage> affected;
        Conflict(String message) {this(message,List.of());}
        Conflict(String message,List<Usage> affected) {super(message);this.affected=affected;}
    }

    public List<Map<String,Object>> list() {
        return summaries("metric_dataset d WHERE d.deleted_at IS NULL");
    }

    public ListPage<Map<String,Object>> page(int page, String search, String source, String selected) {
        String from = " FROM metric_dataset WHERE deleted_at IS NULL";
        var args = new ArrayList<Object>();
        if (!source.isEmpty()) {
            from += " AND CONCAT(source_db,'.',source_table)=?";
            args.add(source);
        }
        if (!selected.isBlank()) {
            from += " AND id=?";
            args.add(id(selected));
        }
        if (!search.isBlank()) {
            from += " AND LOCATE(?,LOWER(CONCAT_WS(' ',code,name,owner_name,CONCAT(source_db,'.',source_table))))>0";
            args.add(ListPage.term(search));
        }
        String window = "(SELECT *" + from + " ORDER BY id DESC" + ListPage.limit(page) + ") d";
        return new ListPage<>(summaries(window,args.toArray()),ListPage.count(db,from,args));
    }

    private List<Map<String,Object>> summaries(String window, Object... args) {
        return db.query("""
                SELECT d.id,d.code,d.name,d.owner_name,d.source_db,d.source_table,d.partition_column,d.verified_at,d.revision,
                (SELECT COUNT(*) FROM metric_dataset_field f WHERE f.dataset_id=d.id AND f.active) field_count,
                (SELECT COUNT(DISTINCT metric_code) FROM metric_dataset_usage u WHERE u.dataset_id=d.id) usage_count
                FROM """ + " " + window + " ORDER BY d.id DESC",(rs,i)->Map.<String,Object>of("id",rs.getString(1),"code",rs.getString(2),"name",rs.getString(3),
                "owner",rs.getString(4),"source",rs.getString(5)+"."+rs.getString(6),"partitionColumn",Objects.toString(rs.getString(7),""),
                "verifiedAt",rs.getTimestamp(8).toInstant().toString(),"revision",rs.getLong(9),"fields",rs.getInt(10),"references",rs.getInt(11)),args);
    }

    private long id(String value) {
        require(value!=null && value.matches("[1-9][0-9]{0,17}"),"数据集 ID 无效");
        return Long.parseLong(value);
    }

    public Optional<String> binding(String source) {
        String[] parts = source.split("[.]", -1);
        return db.query("SELECT id FROM metric_dataset WHERE source_db=? AND source_table=?",
                (rs, i) -> rs.getString(1), parts[0], parts[1]).stream().findFirst();
    }

    public Dataset get(String key) {
        return tx.execute(status->load(id(key),false));
    }

    private Dataset load(long id,boolean lock) {
        var records=db.query("SELECT * FROM metric_dataset WHERE id=? AND deleted_at IS NULL"+(lock?" FOR UPDATE":""),(rs,i)->{
            var partition=new Partition(rs.getString("partition_column"),"ALL",null,null);
            var fields=new ArrayList<Field>();
            var columns=new ArrayList<Column>();
            String kind=rs.getString("source_kind");
            db.query("SELECT * FROM metric_dataset_field WHERE dataset_id=? AND active ORDER BY ordinal_no",r->{
                String name=r.getString("column_name");
                columns.add(new Column(name,r.getString("source_type"),r.getString("source_comment"),kind));
                fields.add(new Field(name,r.getString("label"),r.getBoolean("can_calc"),r.getBoolean("can_group"),r.getBoolean("can_filter")));
            },id);
            var config=new Draft(rs.getString("code"),rs.getString("name"),
                    rs.getString("source_db")+"."+rs.getString("source_table"),rs.getString("grain"),
                    rs.getString("owner_name"),rs.getString("frequency"),rs.getString("description"),
                    partition,rs.getString("schema_hash"),rs.getLong("revision"),fields);
            return new Dataset(Long.toString(id),config,columns,rs.getTimestamp("verified_at").toInstant().toString());
        },id);
        require(!records.isEmpty(),"数据集不存在");
        return records.getFirst();
    }

    public Set<String> blockers(String key) {
        id(key);
        var blockers=new LinkedHashSet<String>();
        // A pending draft can use a different dataset from the active release.
        for(var metric:graph.active().values()) {
            if(key.equals(metric.datasetId()))
                blockers.add(metric.name()+" ("+metric.code()+" · 已发布)");
        }
        return blockers;
    }

    public void delete(String key, long revision, String actor) {
        long dataset=id(key);
        tx.executeWithoutResult(status -> {
            // Match the lock order of draft saves, releases and restores.
            graph.lock();
            var current=load(dataset,true);
            if(current.config().revision()!=revision) throw new Conflict("数据集已变更，请刷新后重新确认");
            var blockers=blockers(key);
            if(!blockers.isEmpty()) throw new Conflict("请先解除以下指标的引用："+String.join("、",blockers));
            db.update("""
                    UPDATE metric_dataset SET deleted_at=CURRENT_TIMESTAMP(6),updated_by=?,revision=revision+1,
                    code=NULL,name=NULL,source_db=NULL,source_table=NULL WHERE id=?
                    """,actor,dataset);
        });
    }

    public List<Usage> references(String key) {
        return db.query("""
                SELECT metric_code,metric_name,version_label,live,column_name,usage_kind
                FROM metric_dataset_usage WHERE dataset_id=? ORDER BY metric_code,version_label,column_name
                """,(rs,i)->new Usage(rs.getString(1),rs.getString(2),rs.getString(3),rs.getBoolean(4),
                rs.getString(5),rs.getString(6)),id(key));
    }

    public List<Map<String,Object>> history(String key) {
        return db.query("""
                SELECT dataset_revision,actor,created_at,diff_json FROM metric_dataset_schema_history
                WHERE dataset_id=? ORDER BY dataset_revision DESC LIMIT 50
                """,(rs,i)->Map.<String,Object>of("revision",rs.getLong(1),"actor",rs.getString(2),
                "at",rs.getTimestamp(3).toInstant().toString(),"diff",rs.getString(4)),id(key));
    }

    private static List<Change> diff(List<Column> previous,List<Column> incoming) {
        var old=new LinkedHashMap<String,Column>();
        previous.forEach(c->old.put(c.name(),c));
        var result=new ArrayList<Change>();
        for(var c:incoming) {
            var before=old.remove(c.name());
            if(before==null) result.add(new Change(c.name(),"新增",null,c.type()));
            else {
                if(!before.type().equals(c.type())) result.add(new Change(c.name(),"类型变更",before.type(),c.type()));
                if(!before.comment().equals(c.comment())) result.add(new Change(c.name(),"注释变更",before.comment(),c.comment()));
            }
        }
        old.values().forEach(c->result.add(new Change(c.name(),"删除",c.type(),null)));
        return result;
    }

    private static List<Usage> affected(Dataset before, Draft d, List<Change> changes,List<Usage> refs) {
        var old=before.config();
        boolean rebound=!old.source().equals(d.source()) || !Objects.equals(old.partition().column(),d.partition().column());
        var changed=changes.stream().filter(x->x.kind().equals("删除")||x.kind().equals("类型变更"))
                .map(Change::column).collect(Collectors.toSet());
        var fields=d.fields().stream().collect(Collectors.toMap(Field::name,Function.identity()));
        return refs.stream().filter(u->{
            if(rebound || changed.contains(u.column())) return true;
            if(u.kind().equals("SOURCE"))return false;
            if(u.kind().equals("INHERIT")) return !old.partition().equals(d.partition());
            Field f=fields.get(u.column());
            if(f==null)return true;
            return switch(u.kind()) {
                case "CALC" -> !f.calc();
                case "GROUP" -> !f.group();
                case "FILTER","TRIAL_FILTER" -> !f.filter();
                default -> false;
            };
        }).toList();
    }

    public Review review(String key, Request request) {
        var before=get(key);
        var now=source.inspect(request,false);
        var changes=diff(before.columns(),now.columns());
        var d=before.config();
        if(!request.source().equals(d.source()))changes.addFirst(new Change("—","更换来源",d.source(),request.source()));
        var refs=references(key);
        return new Review(now,changes,request.source().equals(d.source())?affected(before,d,changes,refs):refs);
    }

    private static String text(String value,int max,String name) {
        String s=Objects.toString(value,"").strip();
        require(!s.isBlank() && s.length()<=max,name+"必填，最多 "+max+" 字");
        return s;
    }

    public Dataset save(String key,Draft input,String actor) {
        String code=text(input.code(),64,"编码").toUpperCase(Locale.ROOT);
        require(code.length()<=64,"编码过长");
        String name=text(input.name(),128,"数据集名称");
        String owner=text(input.owner(),128,"技术负责人");
        String grain=text(input.grain(),256,"数据粒度");
        String frequency=Objects.toString(input.frequency(),"").strip();
        String description=Objects.toString(input.description(),"").strip();
        require(frequency.length()<=64 && description.length()<=1000,"更新频率或描述过长");
        require(input.fields()!=null && !input.fields().isEmpty(),"请先同步表结构");
        // Dataset configuration identifies a column only. Older clients may still send a read policy.
        var p=new Partition(input.partition()==null ? null : input.partition().column(),"ALL",null,null);
        var now=source.inspect(new Request(input.source(),p,null),false);
        if(!now.hash().equals(input.hash())) throw new Conflict("来源表结构已变化，请重新同步并确认");
        p=DatasetSource.partition(p,now.columns());
        var fields=input.fields();
        require(fields.size()==now.columns().size(),"字段数量不一致，请重新同步");
        for(int i=0;i<fields.size();i++){
            var f=fields.get(i);
            require(f!=null && now.columns().get(i).name().equals(f.name()),"字段或顺序不一致，请重新同步");
            text(f.label(),256,"字段显示名称");
        }
        var d=new Draft(code,name,input.source(),grain,owner,frequency,description,p,now.hash(),input.revision(),fields);
        return tx.execute(status->persist(key,d,now.columns(),actor));
    }

    private Dataset persist(String key,Draft d,List<Column> columns,String actor) {
        long datasetId;
        var parts=d.source().split("\\.");
        var p=d.partition();
        var kind=columns.getFirst().kind();
        List<Change> changes;
        if(key==null) {
            db.update("""
                    INSERT INTO metric_dataset(code,name,source_db,source_table,source_kind,grain,owner_name,description,
                    frequency,partition_column,partition_mode,start_day,end_day,schema_hash,revision,updated_by,verified_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,1,?,CURRENT_TIMESTAMP(6))
                    """,d.code(),d.name(),parts[0],parts[1],kind,d.grain(),d.owner(),d.description(),d.frequency(),
                    p.column(),p.mode(),p.start(),p.end(),d.hash(),actor);
            datasetId=db.queryForObject("SELECT id FROM metric_dataset WHERE code=?",Long.class,d.code());
            changes=diff(List.of(),columns);
        } else {
            datasetId=id(key);
            var old=load(datasetId,true);
            var previous=old.config();
            if(!previous.revision().equals(d.revision()))throw new Conflict("数据集已更新，请重新打开配置");
            changes=diff(old.columns(),columns);
            boolean rebind=!previous.source().equals(d.source());
            if(rebind)changes.addFirst(new Change("—","更换来源",previous.source(),d.source()));
            if(!previous.partition().equals(p))changes.add(new Change("—","分区设置",store.json(previous.partition()),store.json(p)));
            var affected=affected(old,d,changes,references(key));
            if(affected.stream().anyMatch(Usage::live))throw new Conflict("请先停用受影响的已发布指标",affected);
            db.update("""
                    UPDATE metric_dataset SET code=?,name=?,source_db=?,source_table=?,source_kind=?,grain=?,owner_name=?,
                    description=?,frequency=?,partition_column=?,schema_hash=?,
                    revision=revision+1,updated_by=?,verified_at=CURRENT_TIMESTAMP(6) WHERE id=?
                    """,d.code(),d.name(),parts[0],parts[1],kind,d.grain(),d.owner(),d.description(),d.frequency(),
                    p.column(),d.hash(),actor,datasetId);
        }
        db.update("UPDATE metric_dataset_field SET active=FALSE WHERE dataset_id=?",datasetId);
        db.batchUpdate("""
                INSERT INTO metric_dataset_field(dataset_id,column_name,source_type,source_comment,label,ordinal_no,
                can_calc,can_group,can_filter,active) VALUES(?,?,?,?,?,?,?,?,?,TRUE)
                ON DUPLICATE KEY UPDATE source_type=VALUES(source_type),source_comment=VALUES(source_comment),
                label=VALUES(label),ordinal_no=VALUES(ordinal_no),can_calc=VALUES(can_calc),
                can_group=VALUES(can_group),can_filter=VALUES(can_filter),active=TRUE
                """,java.util.stream.IntStream.range(0,columns.size()).mapToObj(i->{
                    var c=columns.get(i);var f=d.fields().get(i);
                    return new Object[]{datasetId,c.name(),c.type(),c.comment(),f.label().strip(),i,f.calc(),f.group(),f.filter()};
                }).toList());
        var saved=load(datasetId,false);
        db.update("""
                INSERT INTO metric_dataset_schema_history(dataset_id,dataset_revision,schema_hash,snapshot_json,diff_json,actor)
                VALUES(?,?,?,?,?,?)
                """,datasetId,saved.config().revision(),d.hash(),store.json(saved),store.json(changes),actor);
        return saved;
    }
}
