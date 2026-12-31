package com.dorisjobs.metric;

import com.dorisjobs.ListPage;

import java.security.Principal;
import java.util.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/metric-domains")
public class MetricDomainController {
    private final JdbcTemplate db;

    public MetricDomainController(JdbcTemplate db) {
        this.db = db;
    }

    public record Domain(String id, String code, String name, String dept, String owner,
                         String desc, Boolean enabled, Long revision) {}

    private List<Domain> read(String suffix, Object... args) {
        return db.query("""
                SELECT id, code, name, department, owner_name, description, enabled, revision
                FROM metric_domain
                """ + suffix, (rs, index) -> new Domain(rs.getString("id"), rs.getString("code"),
                rs.getString("name"), rs.getString("department"), rs.getString("owner_name"),
                rs.getString("description"), rs.getBoolean("enabled"),
                rs.getLong("revision")), args);
    }

    @GetMapping
    public List<Domain> list() {
        return read("ORDER BY id");
    }

    @GetMapping("/page")
    public ListPage<Domain> page(@RequestParam int page, @RequestParam(defaultValue="") String search,
            @RequestParam(required=false) Boolean enabled) {
        var args = new ArrayList<Object>();
        String where = "WHERE 1=1";
        if (enabled != null) {
            where += " AND enabled=?";
            args.add(enabled);
        }
        if (!search.isBlank()) {
            where += " AND LOCATE(?,LOWER(CONCAT_WS(' ',name,code,department,owner_name)))>0";
            args.add(ListPage.term(search));
        }
        return new ListPage<>(read(where + " ORDER BY id" + ListPage.limit(page),args.toArray()),
                ListPage.count(db,"FROM metric_domain " + where,args));
    }

    private static String text(String value, String label, int limit) {
        String trimmed = Objects.toString(value, "").strip();
        if (trimmed.isEmpty() || trimmed.length() > limit)
            throw new IllegalArgumentException(label + "必填，最多 " + limit + " 字");
        return trimmed;
    }

    private static Domain validate(Domain d) {
        String code = MetricRules.code(d.code(), "主题域编码");
        String desc = Objects.toString(d.desc(), "").strip();
        if (desc.length() > 1000)
            throw new IllegalArgumentException("描述最多 1000 字");
        if (d.enabled() == null)
            throw new IllegalArgumentException("请填写启用状态");
        return new Domain(d.id(), code, text(d.name(), "主题域名称", 128),
                text(d.dept(), "主责部门", 128), text(d.owner(), "负责人", 128),
                desc, d.enabled(), d.revision());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Domain create(@RequestBody Domain input, Principal principal) {
        Domain d = validate(input);
        String actor = principal == null ? "demo" : principal.getName();
        db.update("""
                INSERT INTO metric_domain
                (code,name,department,owner_name,description,sort_no,enabled,created_by,updated_by)
                VALUES (?,?,?,?,?,0,?,?,?)
                """, d.code(), d.name(), d.dept(), d.owner(), d.desc(), d.enabled(), actor, actor);
        return read("WHERE code=?", d.code()).getFirst();
    }

    @PutMapping("/{id}")
    @Transactional
    public ResponseEntity<?> update(@PathVariable String id, @RequestBody Domain input, Principal principal) {
        Domain d = validate(input);
        if (!id.matches("[1-9][0-9]{0,17}") || d.revision() == null)
            throw new IllegalArgumentException("主题域 ID 或修订号无效");
        var current = read("WHERE id=?", Long.parseLong(id));
        if (current.isEmpty()) return ResponseEntity.status(404).body(Map.of("message","主题域不存在"));
        int changed = db.update("""
                UPDATE metric_domain SET code=?,name=?,department=?,owner_name=?,description=?,
                enabled=?,updated_by=?,updated_at=CURRENT_TIMESTAMP(6),revision=revision+1
                WHERE id=? AND revision=?
                """, d.code(), d.name(), d.dept(), d.owner(), d.desc(), d.enabled(),
                principal == null ? "demo" : principal.getName(), Long.parseLong(id), d.revision());
        if (changed == 0) return ResponseEntity.status(409).body(Map.of("message","主题域已更新，请返回列表刷新后重新编辑"));
        return ResponseEntity.ok(read("WHERE id=?", Long.parseLong(id)).getFirst());
    }

    @ExceptionHandler(DuplicateKeyException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String,String> duplicate() {
        return Map.of("message", "主题域名称或编码已使用");
    }
}
