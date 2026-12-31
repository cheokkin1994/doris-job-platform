package com.dorisjobs.sql;

import static com.dorisjobs.model.Models.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.*;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.select.Select;
import org.springframework.stereotype.Component;

@Component
public class SqlPolicy {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern CREATE = Pattern.compile(
        "(?is)^CREATE\\s+JOB\\s+([A-Za-z_][A-Za-z0-9_]*)\\s+ON\\s+SCHEDULE\\s+(.+?)\\s+DO\\s+INSERT\\s+INTO\\s+([`\\w.]+)\\s*(\\([^)]*\\))?\\s*((?:SELECT|WITH)\\b.+)$");
    private static final Pattern EVERY = Pattern.compile("(?is)^EVERY\\s+([1-9][0-9]*)\\s+(WEEK|DAY|HOUR|MINUTE)(?:\\s+STARTS\\s+'([^']+)')?(?:\\s+ENDS\\s+'([^']+)')?$");
    private static final Pattern AT = Pattern.compile("(?is)^AT\\s+'([^']+)'$");

    /** 校验单个标识符并添加反引号，限制动态 SQL 中的名称输入。 */
    public String identifier(String name) {
        require(name != null && NAME.matcher(name).matches(), "名称只能包含英文字母、数字和下划线，并以字母或下划线开头");
        return "`" + name + "`";
    }
    /** 校验库名.表名格式，并分别引用两个标识符。 */
    public String table(String name) {
        require(name != null, "请选择目标表");
        String[] parts = name.replace("`", "").split("\\.", -1);
        require(parts.length == 2, "目标表须使用 库名.表名 格式");
        return identifier(parts[0]) + "." + identifier(parts[1]);
    }
    /** 校验单条只读 SELECT 或 WITH 查询，拒绝已识别的副作用语法。 */
    public String select(String sql) {
        require(sql != null && !sql.isBlank() && sql.length() <= 100_000, "查询 SQL 不能为空，且不能超过 100000 字符");
        String clean = single(sql), tokens = masked(clean);
        require(!Pattern.compile("(?i)\\b(INTO|OUTFILE|DUMPFILE|FOR\\s+UPDATE|LOCK|SLEEP|BENCHMARK)\\b|:=").matcher(tokens).find(), "仅支持无副作用的 SELECT 查询");
        try {
            require(CCJSqlParserUtil.parse(clean) instanceof Select, "仅支持单条 SELECT 或 WITH 查询");
        } catch (IllegalArgumentException e) { throw e; }
        catch (Exception e) { throw new IllegalArgumentException("无法解析 SELECT，请检查语法；当前版本不接受无法识别的 SQL 扩展"); }
        return clean;
    }
    /** 统一模板和原生 Job 配置，校验目标表、SQL、调度及备注。 */
    public Draft normalize(Draft d) {
        require(d != null && d.name() != null && !d.name().isBlank() && d.name().trim().length() <= 256, "Job 名称必填，最多 256 字");
        table(d.target()); identifier(d.dateColumn());
        require(Set.of("TEMPLATE", "FULL_SQL").contains(d.mode()), "请选择正确的编写方式");
        String compute, raw = d.nativeSql(); Schedule schedule = d.schedule();
        if ("FULL_SQL".equals(d.mode())) {
            Matcher m = CREATE.matcher(single(raw));
            require(m.matches(), "完整 SQL 仅支持 CREATE JOB ... ON SCHEDULE ... DO INSERT INTO 库.表 [(字段)] SELECT/WITH ...；其他语法暂不支持");
            require(m.group(3).replace("`", "").equals(d.target()), "完整 SQL 的目标表与所选表不一致");
            if (m.group(4) != null) for (String c : m.group(4).replace("(", "").replace(")", "").split(",")) identifier(c.trim().replace("`", ""));
            schedule = parseSchedule(m.group(2)); compute = select(m.group(5));
        } else compute = select(d.computeSql());
        schedule = validateSchedule(schedule);
        require(d.publishNote() == null || d.publishNote().length() <= 2000, "发布备注最多 2000 字");
        require(d.description() == null || d.description().length() <= 2000, "任务备注最多 2000 字");
        return new Draft(d.jobId(), d.baseVersion(), d.name().trim(), d.target(), d.dateColumn(), d.mode(), compute,
            raw, schedule, d.tagIds() == null ? List.of() : d.tagIds().stream().distinct().toList(), d.publishNote(), d.rollbackFrom(), d.description());
    }
    /** 从原生调度文本解析 AT 或 EVERY 配置，不执行 SQL。 */
    private Schedule parseSchedule(String s) {
        Matcher at = AT.matcher(s.trim()), every = EVERY.matcher(s.trim());
        if (at.matches()) return new Schedule("AT", null, null, at.group(1), null, null);
        require(every.matches(), "调度仅支持 AT 或 EVERY 周、天、小时、分钟，及可选 STARTS/ENDS");
        return new Schedule("EVERY", Integer.valueOf(every.group(1)), every.group(2).toUpperCase(), null, every.group(3), every.group(4));
    }
    /** 校验调度类型、间隔及起止时间，补齐未提供的周期开始时间。 */
    public Schedule validateSchedule(Schedule s) {
        require(s != null, "请填写调度");
        if ("AT".equals(s.type())) { future(s.at()); return s; }
        require("EVERY".equals(s.type()) && s.interval() != null && s.interval() > 0 && s.interval() <= 100000
            && Set.of("WEEK", "DAY", "HOUR", "MINUTE").contains(s.unit()), "周期调度的间隔和单位无效");
        // 首次执行留出发布切换时间；实际时间会展示在 SQL 预览中。
        String starts = blank(s.starts()) ? LocalDateTime.now(ZONE).plusMinutes(2).withNano(0).toString() : s.starts();
        future(starts);
        if (!blank(s.ends())) require(time(s.ends()).isAfter(time(starts)), "结束时间须晚于开始时间");
        return new Schedule("EVERY", s.interval(), s.unit(), null, starts, s.ends());
    }
    /** 要求首次执行时间至少晚于当前上海时间 10 秒。 */
    private void future(String s) { require(time(s).isAfter(LocalDateTime.now(ZONE).plusSeconds(10)), "执行或开始时间须晚于当前时间至少 10 秒，请重新设置"); }
    /** 将输入时间解析为本地日期时间，非法格式转换为业务错误。 */
    private LocalDateTime time(String s) {
        try { return LocalDateTime.parse(s.replace(' ', 'T')); }
        catch (Exception e) { throw new IllegalArgumentException("时间格式无效"); }
    }
    /** 将调度时间统一格式化为 Doris SQL 使用的时间文本。 */
    private String sqlTime(String s) { return time(s).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")); }
    /** 根据已校验配置生成原生 CREATE JOB SQL。 */
    public String ddl(Draft d, String nativeName) {
        identifier(nativeName);
        Schedule s = d.schedule();
        String schedule = "AT".equals(s.type()) ? "AT '" + sqlTime(s.at()) + "'" : "EVERY " + s.interval() + " " + s.unit()
            + (blank(s.starts()) ? "" : " STARTS '" + sqlTime(s.starts()) + "'") + (blank(s.ends()) ? "" : " ENDS '" + sqlTime(s.ends()) + "'");
        String columns = "";
        if ("FULL_SQL".equals(d.mode())) { Matcher m = CREATE.matcher(single(d.nativeSql())); require(m.matches(), "完整 SQL 无效"); columns = m.group(4) == null ? "" : " " + m.group(4); }
        return "CREATE JOB " + nativeName + "\nON SCHEDULE " + schedule + "\nDO INSERT INTO " + table(d.target()) + columns + "\n" + d.computeSql() + ";";
    }
    /** 校验日期占位符并替换为指定业务日，再检查生成的计算查询。 */
    public String renderDate(String sql, LocalDate day, String mode) {
        require(Set.of("SINGLE_DAY", "DATE_RANGE").contains(mode), "日期模板模式无效");
        Set<String> parameters = new HashSet<>(); Matcher matcher = Pattern.compile("\\$\\{([^}]+)}").matcher(sql);
        while (matcher.find()) parameters.add(matcher.group(1));
        require(parameters.equals("SINGLE_DAY".equals(mode) ? Set.of("dt") : Set.of("start_dt", "end_dt")), "模板须包含正确的日期参数：${dt} 或 ${start_dt} 与 ${end_dt}");
        return select(sql.replace("${dt}", "CAST('" + day + "' AS DATE)")
            .replace("${start_dt}", "CAST('" + day + "' AS DATE)")
            .replace("${end_dt}", "CAST('" + day.plusDays(1) + "' AS DATE)"));
    }
    /** 限制输入为单条 SQL，处理末尾分号。 */
    public String single(String sql) {
        require(sql != null && !sql.isBlank(), "SQL 不能为空");
        String clean = sql.strip().replaceFirst(";\\s*$", "");
        require(!masked(clean).contains(";"), "每个任务仅允许一条 SQL，不支持多语句");
        return clean;
    }
    // 不在注释和字符串内判断关键字或分号；拒绝可执行注释。
    /** 屏蔽字符串和注释内容，供语句及副作用检查使用。 */
    public String masked(String sql) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < sql.length();) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"' || c == '`') {
                char quote = c; out.append(' '); i++; boolean closed = false;
                while (i < sql.length()) {
                    char k = sql.charAt(i++);
                    if (k == '\\' && i < sql.length()) { i++; continue; }
                    if (k == quote) { if (i < sql.length() && sql.charAt(i) == quote) { i++; continue; } closed = true; break; }
                }
                require(closed, "SQL 引号未闭合");
            } else if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                require(i + 2 >= sql.length() || sql.charAt(i + 2) != '!', "不接受可执行注释");
                int end = sql.indexOf("*/", i + 2); require(end >= 0, "SQL 注释未闭合"); i = end + 2; out.append(' ');
            } else if (c == '#' || (c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-')) {
                int end = sql.indexOf('\n', i); i = end < 0 ? sql.length() : end; out.append(' ');
            } else { out.append(c); i++; }
        }
        return out.toString();
    }
    /** 统一判断字符串是否为空或仅含空白。 */
    public static boolean blank(String s) { return s == null || s.isBlank(); }
    /** 检查业务前置条件；不满足时抛出可展示的参数异常。 */
    public static void require(boolean condition, String message) { if (!condition) throw new IllegalArgumentException(message); }
}
