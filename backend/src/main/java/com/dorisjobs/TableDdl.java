package com.dorisjobs;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;
import static com.dorisjobs.SqlPolicy.require;

/** Keep the target outside the editable clause. Each request produces a single statement. */
final class TableDdl {
    record Change(String target, String action, String clause, String snapshot, String token, List<String> clauses) {
        Change(String target, String action, String clause, String snapshot, String token) {
            this(target, action, clause, snapshot, token, List.of());
        }

        boolean changesColumns() {
            return "COLUMNS".equals(action) || ("ALTER".equals(action) && clause != null &&
                    clause.strip().matches("(?is)^(ADD|DROP|MODIFY)\\s+COLUMN\\s+.*"));
        }

        boolean sensitive() {
            if ("COLUMNS".equals(action)) return clauses.stream().anyMatch(c -> !c.startsWith("ADD "));
            return "DROP".equals(action) || "ALTER".equals(action) &&
                    clause.strip().matches("(?is)^(DROP|RENAME|MODIFY\\s+COLUMN)\\s+.*");
        }
    }
    private static final String ID = "(?:[A-Za-z_][A-Za-z0-9_]*|`[A-Za-z_][A-Za-z0-9_]*`)";
    private static final String TEXT = "'[^'\\\\;\\r\\n]{0,512}'";
    private static final String TYPE = "(?:BOOLEAN|TINYINT|SMALLINT|INT|BIGINT|LARGEINT|DATE|DATETIME|FLOAT|DOUBLE|STRING|VARCHAR\\(\\d{1,5}\\)|DECIMAL\\(\\d{1,2}, *\\d{1,2}\\))";
    private static final String COLUMN = ID+" +"+TYPE+"(?: +(SUM|MIN|MAX|REPLACE|REPLACE_IF_NOT_NULL))?"
            +"(?: +(?:NOT +)?NULL)?(?: +DEFAULT +"+TEXT+")?(?: +COMMENT +"+TEXT+")?";
    private static final String VALUE = "\"[a-zA-Z0-9_.:+ -]{1,128}\"";
    private static final String PROPERTY = "\"(?:replication_num|compression|dynamic_partition\\.(?:enable|start|end|time_unit|prefix|buckets)|enable_unique_key_merge_on_write)\" *= *"+VALUE;
    private static final String DAY = "'\\d{4}-\\d{2}-\\d{2}'";
    private static final Pattern ALTER = Pattern.compile("(?i)(?:(?:ADD|MODIFY) +COLUMN +"+COLUMN+
            "|DROP +COLUMN +"+ID+"|RENAME +COLUMN +"+ID+" +"+ID+
            "|DROP +PARTITION +"+ID+"|ADD +PARTITION +"+ID+" +VALUES +\\[\\(("+DAY+")\\), *\\(("+DAY+")\\)\\)"+
            "|SET *\\( *"+PROPERTY+" *\\)|MODIFY +COMMENT +"+TEXT+")");
    private static final Pattern COLUMN_CHANGE = Pattern.compile(
            "(?:ADD COLUMN "+COLUMN+"(?: AFTER "+ID+")?|MODIFY COLUMN "+COLUMN+"|DROP COLUMN "+ID+")");
    private static final String IDS = "\\( *"+ID+"(?: *, *"+ID+")* *\\)";
    private static final Pattern CREATE = Pattern.compile("(?i)\\( *"+COLUMN+"(?: *, *"+COLUMN+"){0,99} *\\)"+
            " +(?:DUPLICATE|UNIQUE|AGGREGATE) +KEY *"+IDS+"(?: +COMMENT +"+TEXT+")?"+
            "(?: +(?:AUTO +PARTITION +BY +RANGE *\\(date_trunc\\("+ID+", *'(?:day|month|year)'\\)\\) *\\(\\)|PARTITION +BY +RANGE *\\("+ID+"\\) *\\(\\)))?"+
            " +DISTRIBUTED +BY +HASH *"+IDS+" +BUCKETS +(?:AUTO|[1-9][0-9]{0,3})"+
            " +PROPERTIES *\\( *"+PROPERTY+"(?: *, *"+PROPERTY+"){0,12} *\\)");

    static String compile(SqlPolicy policy, Change change) {
        String table = policy.table(change.target());
        String clause = Objects.toString(change.clause(),"").strip().replaceAll("[\\r\\n\\t]+"," ");
        require(clause.length() < 16000 && !clause.contains(";"), "仅支持单条 DDL 子句");
        return switch (Objects.toString(change.action(),"")) {
            case "CREATE" -> {
                require(CREATE.matcher(clause).matches(),"请核对字段、键、分桶和表属性，或使用可视化建表模板");
                yield "CREATE TABLE "+table+" "+clause;
            }
            case "COPY" -> "CREATE TABLE "+table+" LIKE "+policy.table(clause);
            case "DROP" -> "DROP TABLE "+table;
            case "COLUMNS" -> {
                var edits = change.clauses();
                require(edits != null && !edits.isEmpty() && edits.size() <= 100, "请选择 1 至 100 项字段变更");
                var names = new HashSet<String>();
                for (String edit : edits) {
                    require(edit != null && edit.length() <= 2048 && COLUMN_CHANGE.matcher(edit).matches(),
                            "字段变更格式无效，请检查名称、类型、默认值与注释");
                    String name = edit.split(" ",4)[2].replace("`","").toLowerCase(Locale.ROOT);
                    require(names.add(name),"同一字段只能修改一次");
                }
                // Doris temporarily renames columns during type changes. Resolve AFTER references first.
                var ordered = edits.stream().sorted(Comparator.comparing(e -> !e.startsWith("ADD "))).toList();
                String sql = "ALTER TABLE "+table+" "+String.join(",\n",ordered);
                require(sql.length() < 16000,"变更过长，请分批提交");
                yield sql;
            }
            case "ALTER" -> {
                var match = ALTER.matcher(clause);
                require(match.matches(),"仅支持单项列变更、表注释、范围分区或允许的表属性，不能包含分号");
                var dates = Pattern.compile(DAY).matcher(clause);
                if (clause.toUpperCase(Locale.ROOT).matches("ADD +PARTITION .*") && dates.find()) {
                    try {
                        var start = LocalDate.parse(dates.group().replace("'",""));
                        require(dates.find() && start.isBefore(LocalDate.parse(dates.group().replace("'",""))),"结束日期必须晚于开始日期");
                    } catch (DateTimeParseException invalid) {
                        throw new IllegalArgumentException("分区日期无效");
                    }
                }
                yield "ALTER TABLE "+table+" "+clause;
            }
            default -> throw new IllegalArgumentException("请选择变更类型");
        };
    }
}
