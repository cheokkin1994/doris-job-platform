package com.dorisjobs.table;

import com.dorisjobs.JdbcDorisGateway;
import com.dorisjobs.ListPage;
import com.dorisjobs.PlatformStore;
import com.dorisjobs.sql.SqlPolicy;

import java.security.Principal;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import static com.dorisjobs.JdbcDorisGateway.field;
import static com.dorisjobs.sql.SqlPolicy.require;
import static com.dorisjobs.table.TableDdl.Change;

@RestController
@RequestMapping("/api/table-admin")
@ConditionalOnProperty(name="platform.mode", havingValue="prod")
public class TableController {
    private final JdbcDorisGateway doris;
    private final JdbcTemplate db;
    private final SqlPolicy policy;
    private final TableChangeTracker tracker;
    private final String secret = UUID.randomUUID().toString();

    public TableController(JdbcDorisGateway doris, JdbcTemplate db, SqlPolicy policy, TableChangeTracker tracker) {
        this.tracker = tracker;
        this.doris = doris;
        this.db = db;
        this.policy = policy;
    }

    @GetMapping
    public Map<String,Object> list(@RequestParam(defaultValue="") String database,
            @RequestParam(defaultValue="") String search, @RequestParam(defaultValue="1") int page) {
        var databases = doris.databases();
        if (database.isBlank()) return Map.of("databases",databases,"tables",List.of(),"total",0);
        require(databases.contains(database),"请选择可访问的业务库");
        String filter = """
                FROM information_schema.tables t
                WHERE t.TABLE_SCHEMA=? AND t.ENGINE IN ('Doris','OLAP') AND t.TABLE_TYPE='BASE TABLE'
                """;
        var args = new ArrayList<String>();
        args.add(database);
        if (!search.isBlank()) {
            filter += " AND LOCATE(?,LOWER(CONCAT(t.TABLE_SCHEMA,'.',t.TABLE_NAME,' ',IFNULL(t.TABLE_COMMENT,''))))>0";
            args.add(ListPage.term(search));
        }
        String window = "SELECT t.TABLE_SCHEMA,t.TABLE_NAME,t.TABLE_COMMENT,t.TABLE_ROWS,t.DATA_LENGTH "
                + filter + " ORDER BY t.TABLE_NAME" + ListPage.limit(page);
        var records = doris.metadata("SELECT p.*,o.TABLE_MODEL,o.PARTITION_NUM FROM (" + window + """
                ) p LEFT JOIN information_schema.table_options o
                  ON p.TABLE_SCHEMA=o.TABLE_SCHEMA AND p.TABLE_NAME=o.TABLE_NAME
                ORDER BY p.TABLE_NAME
                """,args);
        long total = Long.parseLong(field(doris.metadata("SELECT COUNT(*) AS cnt " + filter,args).getFirst(),"cnt"));
        var jobs = new HashMap<String,Long>();
        if (!records.isEmpty()) {
            var names = new ArrayList<String>();
            names.add(database);
            records.forEach(row -> names.add(field(row,"TABLE_NAME")));
            db.query("""
                    SELECT t.db_name,t.table_name,COUNT(DISTINCT t.job_id)
                    FROM target_binding t JOIN target_activation a ON a.target_id=t.target_id
                    WHERE t.db_name=? AND t.table_name IN (
                    """ + String.join(",",Collections.nCopies(records.size(),"?")) + ") GROUP BY t.db_name,t.table_name",
                    rs -> { jobs.put(rs.getString(1)+"."+rs.getString(2),rs.getLong(3)); },names.toArray());
        }
        var tables = records.stream()
                .map(r -> {
                    String name = field(r,"TABLE_SCHEMA")+"."+field(r,"TABLE_NAME");
                    return Map.of("name",name,"comment",field(r,"TABLE_COMMENT"),"model",field(r,"TABLE_MODEL"),
                            "partitions",field(r,"PARTITION_NUM"),"rows",field(r,"TABLE_ROWS"),
                            "bytes",field(r,"DATA_LENGTH"),"jobs",jobs.getOrDefault(name,0L));
                }).toList();
        return Map.of("databases",databases,"tables",tables,"total",total);
    }

    private String definition(String target) {
        String table = policy.table(target);
        require(!target.contains("`"),"请使用未加引号的库名和表名");
        String[] parts = target.split("[.]");
        require(doris.databases().contains(parts[0]),"请选择可访问的业务库");
        var rows = doris.rows("SELECT ENGINE FROM information_schema.tables WHERE TABLE_SCHEMA='"+parts[0]+
                "' AND TABLE_NAME='"+parts[1]+"'",true);
        if (rows.isEmpty()) return "";
        require(Set.of("OLAP","DORIS").contains(field(rows.getFirst(),"ENGINE").toUpperCase(Locale.ROOT)),"仅支持 Doris OLAP 表");
        String ddl = field(doris.rows("SHOW CREATE TABLE "+table,true).getFirst(),"Create Table");
        require(ddl.toUpperCase(Locale.ROOT).contains("ENGINE=OLAP"),"仅支持 Doris OLAP 表");
        return ddl;
    }

    private List<String> dependencies(String target) {
        String[] parts = target.split("[.]");
        return db.queryForList("""
            SELECT DISTINCT CONCAT('Job · ', j.job_name) FROM target_binding t
            JOIN job_definition j ON j.job_id=t.job_id
            JOIN target_activation a ON a.target_id=t.target_id
            WHERE t.db_name=? AND t.table_name=?
            UNION SELECT CONCAT('数据集 · ',COALESCE(name,code,'已绑定')) FROM metric_dataset
            WHERE source_db=? AND source_table=? AND deleted_at IS NULL
            UNION SELECT CONCAT('指标 · ',u.metric_name,' · ',u.version_label) FROM metric_dataset_usage u
            JOIN metric_dataset d ON d.id=u.dataset_id
            WHERE d.source_db=? AND d.source_table=? ORDER BY 1
            """,String.class,parts[0],parts[1],parts[0],parts[1],parts[0],parts[1]);
    }

    @GetMapping("/history")
    public List<Map<String,Object>> history(@RequestParam String target) {
        return historyRows(target," LIMIT 50");
    }

    @GetMapping("/history/page")
    public ListPage<Map<String,Object>> historyPage(@RequestParam String target, @RequestParam int page) {
        String from = "FROM table_change" + (target.isEmpty() ? "" : " WHERE target_name=?");
        return new ListPage<>(historyRows(target,ListPage.limit(page)),
                ListPage.count(db,from,target.isEmpty() ? List.of() : List.of(target)));
    }

    private List<Map<String,Object>> historyRows(String target,String limit) {
        String query = """
                SELECT change_id,target_name,actor,ddl_sql,state,detail,created_at,doris_job_id,progress
                FROM table_change
                """;
        String filter = target.isEmpty() ? "" : " WHERE target_name=?";
        Object[] args = target.isEmpty() ? new Object[0] : new Object[]{target};
        return db.query(query+filter+" ORDER BY created_at DESC,change_id DESC"+limit, (rs,i) -> {
            Map<String,Object> row = new LinkedHashMap<>();
            for (String key : List.of("change_id","target_name","actor","ddl_sql","state","detail","progress"))
                row.put(key,rs.getString(key));
            row.put("job_id",rs.getString("doris_job_id"));
            row.put("created_at",rs.getTimestamp("created_at").toInstant().toString());
            return row;
        },args);
    }

    @GetMapping("/detail")
    public Map<String,Object> detail(@RequestParam String target) {
        String ddl = definition(target);
        require(!ddl.isBlank(),"表不存在或当前账号不可见");
        String table = policy.table(target);
        var columns = doris.rows("SHOW FULL COLUMNS FROM "+table,true).stream()
                .map(r -> Map.of("name",field(r,"Field"),"type",field(r,"Type"),"nullable",field(r,"Null"),
                        "extra",field(r,"Extra"),"key",field(r,"Key"),"comment",field(r,"Comment"),"defaultValue",field(r,"Default"),"emptyDefault","".equals(r.get("Default")))).toList();
        return Map.of("ddl",ddl,"columns",columns,"dependencies",dependencies(target),
                "snapshot",hash(ddl),"history",history(target));
    }

    @GetMapping("/partitions")
    public List<Map<String,Object>> partitions(@RequestParam String target) {
        require(!definition(target).isBlank(),"表不存在");
        return doris.rows("SHOW PARTITIONS FROM "+policy.table(target),false);
    }

    @GetMapping("/progress")
    public List<Map<String,Object>> progress(@RequestParam String target) {
        require(!definition(target).isBlank(),"表不存在");
        return tracker.jobs(target);
    }

    private String hash(String text) {
        return HexFormat.of().formatHex(PlatformStore.hash(text));
    }

    record Plan(String sql,String token,List<String> dependencies,boolean blocked,String before) {}

    private Plan plan(Change change, String actor, String id) {
        String target = change.target();
        if ("CREATE_DATABASE".equals(change.action())) {
            String sql = "CREATE DATABASE " + policy.identifier(target);
            require(target.length() <= 64, "数据库名称不能超过 64 个字符");
            require(!Set.of("mysql","information_schema","performance_schema","sys","__internal_schema")
                    .contains(target.toLowerCase(Locale.ROOT)), "不能创建系统数据库");
            require(change.clause()!=null && change.clause().length()<=256, "建库备注不能超过 256 个字符");
            require(doris.rows("SHOW DATABASES",false).stream()
                    .noneMatch(row -> target.equalsIgnoreCase(field(row,"Database"))),"数据库已存在");
            String token = id+"."+hash(secret+"|"+id+"|"+actor+"|"+sql+"|"+change.clause());
            return new Plan(sql,token,List.of(),false,"");
        }
        String sql = TableDdl.compile(policy,change);
        String before = definition(target);
        boolean creating = sql.startsWith("CREATE");
        require(creating == before.isEmpty(),creating ? "目标已存在" : "表不存在");
        if (!creating) require(hash(before).equals(change.snapshot()),"表结构已变更，请刷新后重试");
        if (!creating && "ALTER".equals(change.action()) &&
                change.clause().strip().matches("(?is)^DROP\\s+PARTITION\\s+.*")) {
            require(before.toUpperCase(Locale.ROOT).contains("PARTITION BY"),"非分区表禁止删除默认分区");
        }
        String source = "";
        if ("COPY".equals(change.action())) {
            source = definition(change.clause().strip());
            require(!source.isBlank(),"复制来源不可用");
        }
        var refs = dependencies(target);
        boolean sensitive = change.sensitive();
        String token = id + "." + hash(secret+"|"+id+"|"+actor+"|"+sql+"|"+before+"|"+source+"|"+refs);
        return new Plan(sql,token,refs,sensitive && !refs.isEmpty(),before);
    }

    @PostMapping("/preview")
    public Plan preview(@RequestBody Change change, Principal principal) {
        return plan(change,principal.getName(),UUID.randomUUID().toString());
    }

    @PostMapping("/execute")
    public synchronized Map<String,String> execute(@RequestBody Change change, Principal principal) {
        String actor = principal.getName();
        require(change.token()!=null && change.token().length()==101,"请先预览 SQL");
        String id = change.token().substring(0,36);
        var plan = plan(change,actor,id);
        require(!plan.blocked(),"请先处理关联 Job 或数据集");
        require(plan.token().equals(change.token()),"变更内容或依赖已变化，请重新预览");
        require(db.queryForObject("SELECT COUNT(*) FROM table_change WHERE change_id=?",Integer.class,id)==0,
                "该变更已经提交，请查看记录");
        require(db.queryForObject("""
                SELECT COUNT(*) FROM table_change WHERE target_name=? AND state IN ('SUBMITTING','RUNNING')
                """,Integer.class,change.target())==0,"该表有变更执行中，请查看变更记录");
        Long previous = change.changesColumns() ? tracker.beforeSubmit(change.target()) : null;
        db.update("""
                INSERT INTO table_change(change_id,target_name,actor,ddl_sql,before_ddl,state,previous_job,detail)
                VALUES(?,?,?,?,?,'SUBMITTING',?,?)
                """,id,change.target(),actor,plan.sql(),plan.before(),previous,
                "CREATE_DATABASE".equals(change.action()) ? change.clause() : null);
        try {
            doris.write(plan.sql());
        } catch (RuntimeException ex) {
            String state = ex instanceof JdbcDorisGateway.RemoteError remote && !remote.uncertain()
                    ? "FAILED" : "CHECK_REQUIRED";
            db.update("UPDATE table_change SET state=?,detail=? WHERE change_id=?",state,ex.getMessage(),id);
            throw ex;
        }
        db.update("UPDATE table_change SET state=? WHERE change_id=?",previous==null?"SUCCEEDED":"RUNNING",id);
        return Map.of("id",id);
    }
}
