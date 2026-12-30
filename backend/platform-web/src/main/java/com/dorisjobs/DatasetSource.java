package com.dorisjobs;

import com.dorisjobs.sql.SqlPolicy;

import static com.dorisjobs.sql.SqlPolicy.require;
import static com.dorisjobs.DatasetModels.*;
import java.sql.*;
import java.time.LocalDate;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class DatasetSource {
    public interface Reader { Connection openDatasetReader() throws SQLException; }
    private final Reader reader;
    private final PlatformConfig config;
    private final SqlPolicy policy;
    private final PlatformStore store;

    public DatasetSource(Reader reader, PlatformConfig config, SqlPolicy policy, PlatformStore store) {
        this.reader = reader;
        this.config = config;
        this.policy = policy;
        this.store = store;
    }

    private PreparedStatement statement(Connection c, String sql) throws SQLException {
        var s = c.prepareStatement(sql);
        s.setQueryTimeout(config.queryTimeoutSeconds());
        return s;
    }

    private List<Column> columns(Connection c, String db, String table) throws SQLException {
        List<Column> out = new ArrayList<>();
        if (config.demo()) {
            try (var rs = c.getMetaData().getColumns(null, db.toUpperCase(Locale.ROOT),
                    table.toUpperCase(Locale.ROOT), "%")) {
                while (rs.next()) {
                    if (!db.equalsIgnoreCase(rs.getString("TABLE_SCHEM")) ||
                            !table.equalsIgnoreCase(rs.getString("TABLE_NAME"))) continue;
                    out.add(new Column(rs.getString("COLUMN_NAME").toLowerCase(Locale.ROOT),
                            rs.getString("TYPE_NAME"), Objects.toString(rs.getString("REMARKS"), ""), "TABLE"));
                }
            }
        } else {
            try (var s = statement(c, """
                    SELECT c.TABLE_SCHEMA,c.TABLE_NAME,c.COLUMN_NAME,c.COLUMN_TYPE,c.COLUMN_COMMENT,t.TABLE_TYPE
                    FROM information_schema.columns c JOIN information_schema.tables t
                    ON c.TABLE_SCHEMA=t.TABLE_SCHEMA AND c.TABLE_NAME=t.TABLE_NAME
                    WHERE c.TABLE_SCHEMA=? AND c.TABLE_NAME=? ORDER BY c.ORDINAL_POSITION
                    """)) {
                s.setString(1, db);
                s.setString(2, table);
                try (var rs = s.executeQuery()) {
                    while (rs.next()) {
                        if (!db.equals(rs.getString(1)) || !table.equals(rs.getString(2))) continue;
                        out.add(new Column(rs.getString(3),rs.getString(4),Objects.toString(rs.getString(5),""),
                                rs.getString(6)));
                    }
                }
            }
        }
        require(!out.isEmpty(),"来源不存在或只读账号无权访问");
        return out;
    }

    public List<String> sources() {
        var names = new TreeSet<String>();
        String sql = config.demo()
                ? "SELECT table_schema,table_name FROM information_schema.tables WHERE table_schema IN ('ODS','DWS','DWS_TEST','ADS')"
                : "SELECT TABLE_SCHEMA,TABLE_NAME FROM information_schema.tables WHERE TABLE_SCHEMA NOT IN "
                  + "('mysql','information_schema','performance_schema','sys','__internal_schema')";
        try (Connection c = reader.openDatasetReader(); var s = statement(c, sql); var rs = s.executeQuery()) {
            while (rs.next()) {
                String name = rs.getString(1) + "." + rs.getString(2);
                names.add(config.demo() ? name.toLowerCase(Locale.ROOT) : name);
            }
        } catch (SQLException ex) {
            throw new JdbcDorisGateway.RemoteError(ex);
        }
        return List.copyOf(names);
    }

    public Inspection inspect(Request request, boolean preview) {
        require(request != null && request.source()!=null,"请选择来源表");
        String[] parts=request.source().split("\\.",-1);
        require(parts.length==2 && !Set.of("mysql","information_schema","performance_schema","sys","__internal_schema")
                .contains(parts[0].toLowerCase(Locale.ROOT)), "请选择业务库中的表或视图");
        String table=policy.identifier(parts[0])+"."+policy.identifier(parts[1]);
        if (config.demo()) require(Set.of("ods","dws","dws_test","ads").contains(parts[0])
                && request.source().equals(request.source().toLowerCase(Locale.ROOT)), "来源不在演示库中");
        try (Connection c=reader.openDatasetReader()) {
            var fields=columns(c,parts[0],parts[1]);
            String hash=HexFormat.of().formatHex(PlatformStore.hash(store.json(List.of(request.source(),fields))));
            var p=resolve(partition(request.partition(), fields), LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")));
            String where="";
            LocalDate first=p.start(), last=p.end();
            if (!p.mode().equals("ALL")) {
                String col=policy.identifier(p.column());
                if (p.mode().equals("LATEST")) {
                    try (var s=statement(c,"SELECT MAX("+col+") FROM "+table);var rs=s.executeQuery()) {
                        if (rs.next()) {
                            java.sql.Date value=rs.getDate(1);
                            first=value==null ? null : value.toLocalDate();
                        }
                    }
                }
                where=" WHERE "+col+(last==null?" = ?":" BETWEEN ? AND ?");
            }
            List<String> selected=preview ? request.previewFields() : List.of();
            if (preview) {
                require(selected!=null && !selected.isEmpty() && selected.size()<=50,"请明确选择 1 至 50 个预览字段");
                Set<String> available=new HashSet<>();
                fields.forEach(f->available.add(f.name()));
                require(available.containsAll(selected),"预览字段已变更，请重新同步");
            }
            String projection=preview ? String.join(", ",selected.stream().map(policy::identifier).toList()) : "1";
            var rows=new ArrayList<List<String>>();
            boolean hasData=false;
            try (var s=statement(c,"SELECT "+projection+" FROM "+table+where+" LIMIT "+(preview?20:1))) {
                if (!where.isEmpty()) s.setDate(1,first==null?null:java.sql.Date.valueOf(first));
                if (last!=null) s.setDate(2,java.sql.Date.valueOf(last));
                s.setMaxRows(preview?20:1);
                try (var rs=s.executeQuery()) {
                    while(rs.next()) {
                        hasData=true;
                        if (!preview) break;
                        var row=new ArrayList<String>();
                        for(int i=1;i<=selected.size();i++) {
                            String value=rs.getString(i);
                            row.add(value!=null && value.length()>512 ? value.substring(0,512)+"…" : value);
                        }
                        rows.add(row);
                    }
                }
            }
            return new Inspection(hash,fields,first,last,hasData,selected,rows);
        } catch(SQLException e) {
            throw new JdbcDorisGateway.RemoteError(e);
        }
    }

    public static Partition resolve(Partition p, LocalDate today) {
        return switch (p.mode()) {
            case "TODAY" -> new Partition(p.column(),"DAY",today,null);
            case "YESTERDAY" -> new Partition(p.column(),"DAY",today.minusDays(1),null);
            case "LAST_7" -> new Partition(p.column(),"RANGE",today.minusDays(6),today);
            case "LAST_30" -> new Partition(p.column(),"RANGE",today.minusDays(29),today);
            case "LAST_MONTH" -> new Partition(p.column(),"RANGE",today.minusMonths(1).plusDays(1),today);
            default -> p;
        };
    }

    public static Partition partition(Partition p,List<Column> fields) {
        require(p!=null && p.mode()!=null && Set.of("LATEST","TODAY","YESTERDAY","LAST_7","LAST_30","LAST_MONTH","DAY","RANGE","ALL").contains(p.mode()),"请选择分区读取方式");
        if (p.column()==null || p.column().isBlank()) {
            require(p.mode().equals("ALL"),"请指定日期分区字段");
            return new Partition(null,"ALL",null,null);
        }
        require(fields.stream().anyMatch(f->f.name().equals(p.column()) && f.isDate()),"分区字段不存在或不是 DATE 类型");
        if (!p.mode().equals("DAY") && !p.mode().equals("RANGE")) return new Partition(p.column(),p.mode(),null,null);
        require(p.start()!=null,"请选择分区日期");
        if (p.mode().equals("DAY")) return new Partition(p.column(),"DAY",p.start(),null);
        require(p.end()!=null && !p.end().isBefore(p.start()),"请检查分区起止日期");
        return p;
    }
}
