package com.dorisjobs.metric;

import com.dorisjobs.ListPage;
import com.dorisjobs.sql.SqlPolicy;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import static com.dorisjobs.metric.MetricDraftController.id;

@RestController
@RequestMapping("/api/metrics")
public class MetricBrowse {
    private final JdbcTemplate db;
    private final MetricGraph graph;

    public MetricBrowse(JdbcTemplate db, MetricGraph graph) {
        this.db = db;
        this.graph = graph;
    }

    private static String json(String column, String field) {
        return "JSON_UNQUOTE(JSON_EXTRACT(" + column + ", '$." + field + "'))";
    }

    record Summary(String id, String code, String name, String domainId, String datasetId,
                   String datasetName, long revision, boolean stale, String mode, String owner,
                   List<String> tagIds, int publishedVersion, boolean dirty, boolean enabled) {}

    @GetMapping("/page")
    @Transactional(readOnly = true)
    public ListPage<Summary> page(@RequestParam int page, @RequestParam(defaultValue="false") boolean live,
            @RequestParam(defaultValue="") String domain, @RequestParam(defaultValue="") String search) {
        String config = live ? "r.snapshot_json" : "v.config_json";
        String prefix = live ? "config." : "";
        String tagTable = live ? "metric_live_tag" : "metric_tag";
        String dataset = live ? "NULLIF(" + json(config,"datasetId") + ",'null')" : "v.dataset_id";
        String source = live ? """
                FROM metric_current d JOIN metric_release r
                  ON r.metric_id=d.metric_id AND r.version_no=d.version_no
                """ : """
                FROM metric_definition d JOIN metric_version v ON v.metric_id=d.id
                LEFT JOIN metric_current c ON c.metric_id=d.id
                """;
        String key = live ? "d.metric_id" : "d.id";
        String from = source + " JOIN metric_domain t ON t.id=d.domain_id LEFT JOIN metric_dataset s ON s.id="
                + dataset + (live ? " WHERE d.enabled=TRUE" : " WHERE v.version_label='DRAFT' AND d.deleted_at IS NULL");
        var args = new ArrayList<Object>();
        if (!domain.isBlank()) {
            from += " AND d.domain_id=?";
            args.add(id(domain));
        }
        if (!search.isBlank()) {
            var fields = new ArrayList<>(List.of("d.name","d.code","t.name","s.name"));
            for (String field : List.of("owner","techOwner","department","definition"))
                fields.add(json(config,prefix + field));
            from += " AND (LOCATE(?,LOWER(CONCAT_WS(' '," + String.join(",",fields) + ")))>0"
                    + " OR EXISTS (SELECT 1 FROM " + tagTable + " mt JOIN tag_definition g ON g.tag_id=mt.tag_id"
                    + " WHERE mt.metric_id=" + key + " AND LOCATE(?,LOWER(g.tag_name))>0))";
            args.add(ListPage.term(search));
            args.add(ListPage.term(search));
        }
        String state = live ? json(config,"revision") + ",FALSE,d.version_no,FALSE,TRUE" : """
                d.revision,((v.dataset_id IS NOT NULL AND (s.deleted_at IS NOT NULL OR v.dataset_revision<>s.revision))
                OR NOT t.enabled),c.version_no,(c.clean_revision IS NULL OR c.clean_revision<>d.revision),c.enabled
                """;
        String sql = "SELECT " + key + ",d.code,d.name,d.domain_id," + dataset + ",s.name,"
                + json(config,prefix+"calculation.mode") + "," + json(config,prefix+"owner") + "," + state
                + " " + from + (live ? " ORDER BY d.metric_id" : " ORDER BY d.updated_at DESC,d.id DESC") + ListPage.limit(page);
        var rows = db.query(sql,(r,i) -> new Summary(r.getString(1),r.getString(2),r.getString(3),r.getString(4),
                r.getString(5),r.getString(6),r.getLong(9),r.getBoolean(10),r.getString(7),r.getString(8),
                new ArrayList<>(),r.getInt(11),r.getBoolean(12),r.getBoolean(13)),args.toArray());
        // Fetch tags after pagination so multiple tags cannot split one metric across pages.
        if (!rows.isEmpty()) {
            Map<String,List<String>> tags = new HashMap<>();
            rows.forEach(row -> tags.put(row.id(),row.tagIds()));
            db.query("SELECT metric_id,tag_id FROM " + tagTable + " WHERE metric_id IN ("
                    + String.join(",", Collections.nCopies(rows.size(),"?")) + ")",
                    rs -> { tags.get(rs.getString(1)).add(rs.getString(2)); },
                    rows.stream().map(row -> id(row.id())).toArray());
        }
        return new ListPage<>(rows,ListPage.count(db,from,args));
    }

    @GetMapping("/catalog/{key}")
    public MetricDraftController.Draft live(@PathVariable String key) {
        var rows = db.query("""
                SELECT r.snapshot_json FROM metric_current c JOIN metric_release r
                ON r.metric_id=c.metric_id AND r.version_no=c.version_no WHERE c.enabled AND c.metric_id=?
                """, (r,i) -> graph.decode(r.getString(1)),id(key));
        SqlPolicy.require(!rows.isEmpty(),"指标已停用或不存在");
        return rows.getFirst();
    }

    public record References(Set<String> ids, Set<String> codes) {}

    // Resolve only the requested upstream closure. Existing graph-wide validation stays unchanged.
    @PostMapping("/catalog/dependencies")
    @Transactional(readOnly = true)
    public Collection<MetricDraftController.Draft> dependencies(@RequestBody References request) {
        SqlPolicy.require(request.ids()!=null && request.codes()!=null
                && request.ids().size()+request.codes().size()<=1000,"请缩小引用范围");
        Map<String,MetricDraftController.Draft> found = new LinkedHashMap<>();
        Set<String> ids = new LinkedHashSet<>(request.ids());
        Set<String> codes = request.codes();
        while (!ids.isEmpty() || !codes.isEmpty()) {
            var args = new ArrayList<Object>();
            var predicates = new ArrayList<String>();
            if (!ids.isEmpty()) {
                predicates.add("c.metric_id IN (" + String.join(",", Collections.nCopies(ids.size(),"?")) + ")");
                ids.forEach(key -> args.add(id(key)));
            }
            if (!codes.isEmpty()) {
                predicates.add("c.code IN (" + String.join(",", Collections.nCopies(codes.size(),"?")) + ")");
                args.addAll(codes);
            }
            var batch = db.query("""
                    SELECT r.snapshot_json FROM metric_current c JOIN metric_release r
                    ON r.metric_id=c.metric_id AND r.version_no=c.version_no WHERE c.enabled AND (
                    """ + String.join(" OR ", predicates) + ")",
                    (r,i) -> graph.decode(r.getString(1)),args.toArray());
            ids.clear();
            codes = Set.of();
            for (var row : batch) {
                found.put(row.id(),row);
                ids.addAll(MetricGraph.dependencies(row));
            }
            ids.removeAll(found.keySet());
        }
        return found.values();
    }

    record Version(int version, String actor, String at, String note) {}

    @GetMapping("/{key}/versions/page")
    public ListPage<Version> versions(@PathVariable String key, @RequestParam int page) {
        String from = " FROM metric_release WHERE metric_id=?";
        var rows = db.query("SELECT version_no,published_by,published_at,publish_note" + from
                + " ORDER BY version_no DESC" + ListPage.limit(page),
                (r,i) -> new Version(r.getInt(1),r.getString(2),r.getTimestamp(3).toInstant().toString(),r.getString(4)),id(key));
        return new ListPage<>(rows,ListPage.count(db,from,List.of(id(key))));
    }

    @GetMapping("/{key}/versions/{version}")
    public MetricReleases.Release version(@PathVariable String key, @PathVariable int version) {
        var rows = db.query("""
                SELECT snapshot_json,published_by,published_at,publish_note,dataset_json
                FROM metric_release WHERE metric_id=? AND version_no=?
                """,(r,i) -> new MetricReleases.Release(graph.decode(r.getString(1)),r.getString(2),
                r.getTimestamp(3).toInstant().toString(),r.getString(4),graph.context(r.getString(5))),id(key),version);
        SqlPolicy.require(!rows.isEmpty(),"发布版本不存在");
        return rows.getFirst();
    }
}
