package com.dorisjobs;

import java.security.Principal;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import static com.dorisjobs.JdbcDorisGateway.field;
import static com.dorisjobs.SqlPolicy.require;
import static com.dorisjobs.TableDdl.Change;

@RestController
@RequestMapping("/api/table-admin")
@ConditionalOnProperty(name="platform.mode", havingValue="prod")
public class TableController {
    private final JdbcDorisGateway doris;
    private final JdbcTemplate db;
    private final SqlPolicy policy;
    private final String secret = UUID.randomUUID().toString();

    public TableController(JdbcDorisGateway doris, JdbcTemplate db, SqlPolicy policy) {
        this.doris = doris;
        this.db = db;
        this.policy = policy;
    }

    @GetMapping
    public Map<String,Object> list() {
        var databases = doris.databases();
        var tables = doris.rows("SELECT TABLE_SCHEMA,TABLE_NAME,TABLE_COMMENT FROM information_schema.tables WHERE ENGINE IN ('Doris','OLAP') AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_SCHEMA,TABLE_NAME",true)
                .stream().filter(r -> databases.contains(field(r,"TABLE_SCHEMA")))
                .map(r -> Map.of("name",field(r,"TABLE_SCHEMA")+"."+field(r,"TABLE_NAME"),"comment",field(r,"TABLE_COMMENT"))).toList();
        return Map.of("databases",databases,"tables",tables);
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
        String query = "SELECT target_name,actor,ddl_sql,state,detail,created_at FROM table_change ";
        String order = " ORDER BY created_at DESC LIMIT 50";
        if (target.isEmpty()) return db.queryForList(query + order);
        return db.queryForList(query + "WHERE target_name=?" + order,target);
    }

    @GetMapping("/detail")
    public Map<String,Object> detail(@RequestParam String target) {
        String ddl = definition(target);
        require(!ddl.isBlank(),"表不存在或当前账号不可见");
        String table = policy.table(target);
        var columns = doris.rows("SHOW FULL COLUMNS FROM "+table,true).stream()
                .map(r -> Map.of("name",field(r,"Field"),"type",field(r,"Type"),"nullable",field(r,"Null"),
                        "key",field(r,"Key"),"comment",field(r,"Comment"),"defaultValue",field(r,"Default"))).toList();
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
        String[] parts = target.split("[.]");
        return doris.rows("SHOW ALTER TABLE COLUMN FROM "+policy.identifier(parts[0])+
                " WHERE TableName = '"+parts[1]+"' ORDER BY CreateTime DESC LIMIT 20",false);
    }

    private String hash(String text) {
        return HexFormat.of().formatHex(PlatformStore.hash(text));
    }

    record Plan(String sql,String token,List<String> dependencies,boolean blocked,String before) {}

    private Plan plan(Change change, String actor, String id) {
        String target = change.target();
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
        boolean sensitive = sql.startsWith("DROP") || "ALTER".equals(change.action()) &&
                change.clause().strip().matches("(?is)^(DROP|RENAME|MODIFY\\s+COLUMN)\\s+.*");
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
        db.update("INSERT INTO table_change(change_id,target_name,actor,ddl_sql,before_ddl,state) VALUES(?,?,?,?,?,'SUBMITTING')",
                id,change.target(),actor,plan.sql(),plan.before());
        try {
            doris.write(plan.sql());
        } catch (RuntimeException ex) {
            db.update("UPDATE table_change SET state='CHECK_REQUIRED',detail=? WHERE change_id=?",ex.getMessage(),id);
            throw ex;
        }
        db.update("UPDATE table_change SET state='SUBMITTED' WHERE change_id=?",id);
        return Map.of("id",id);
    }
}
