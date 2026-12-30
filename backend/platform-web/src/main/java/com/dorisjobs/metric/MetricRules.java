package com.dorisjobs.metric;

import com.dorisjobs.DatasetModels;
import com.dorisjobs.DatasetSource;
import com.dorisjobs.sql.SqlPolicy;

import static com.dorisjobs.sql.SqlPolicy.require;
import java.util.*;
import java.time.*;
import java.math.BigDecimal;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;

/** Validate draft expressions and collect references. Never execute client SQL. */
final class MetricRules {
    record Calculation(String mode, String function, String field, String expression) {}
    record Rule(String id, String op, String value, String end, String preset) {}
    record Filter(boolean manual, String sql, String join, List<Rule> rules) {}
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties("tags")
    record Config(String definition, String department, String owner, String techOwner, String unit,
                  Integer digits, Calculation calculation, DatasetModels.Partition partition,
                  List<String> dimensions, List<String> trialFields, Filter fixedFilter, Map<String,String> bindings) {
        Config(String definition,String department,String owner,String techOwner,String unit,Integer digits,
               Calculation calculation,DatasetModels.Partition partition,List<String> dimensions,List<String> trialFields,Filter fixedFilter) {
            this(definition,department,owner,techOwner,unit,digits,calculation,partition,dimensions,trialFields,fixedFilter,null);
        }
        boolean derived(){return calculation!=null && "DERIVED".equals(calculation.mode());}
    }
    record Ref(String column, String kind) {}

    private final LocalDate today;
    private final SqlPolicy policy=new SqlPolicy();
    private final Map<String,String> types=new HashMap<>();
    private final List<Object> params=new ArrayList<>();
    private Set<String> trialAllowed;
    private String calculation;
    private String fixed;
    MetricRules() { this(LocalDate.now(ZoneId.of("Asia/Shanghai"))); }
    MetricRules(LocalDate today) { this.today=today; }

    private final Map<String,DatasetModels.Field> fields = new HashMap<>();
    private final Set<Ref> refs = new LinkedHashSet<>();
    private static final Set<String> AGG = Set.of("SUM","AVG","COUNT","MIN","MAX");
    private static final Set<String> SCALAR = Set.of("ROUND","NULLIF","COALESCE","ABS","IFNULL",
            "YEAR","MONTH","DAY","DAYOFMONTH","DATE","DATE_FORMAT","DATEDIFF","LOWER","UPPER",
            "LENGTH","TRIM","CONCAT","SUBSTR","SUBSTRING","FLOOR","CEIL","REPLACE","LEFT","RIGHT");
    private static final Set<String> OPS = Set.of("=","<>","!=",">",">=","<","<=","LIKE");

    static String text(String value, int max, String label) {
        require(value != null && !value.isBlank() && value.strip().length() <= max, label+"必填，最多 "+max+" 字");
        return value.strip();
    }

    static String code(String value, String label) {
        String raw = text(value, 64, label);
        require(raw.matches("[A-Za-z][A-Za-z0-9_]*"),
                label + "须以英文字母开头，只能包含英文字母、数字和下划线");
        return raw.toUpperCase(Locale.ROOT);
    }

    private void use(String name, String kind) {
        if(trialAllowed!=null && kind.equals("FILTER"))
            require(trialAllowed.contains(name),"指标未开放验算筛选字段 "+name);
        var f = fields.get(name);
        require(f != null, "数据集缺少字段 " + name);
        boolean allowed = switch(kind) {
            case "GROUP" -> f.group();
            case "CALC" -> f.calc();
            case "FILTER", "TRIAL_FILTER" -> f.filter();
            case "PARTITION" -> true;
            default -> false;
        };
        require(allowed, "数据集未开放字段 "+name+" 的"+switch(kind) {
            case "GROUP" -> "分组"; case "CALC" -> "计算"; default -> "筛选";
        }+"权限");
        refs.add(new Ref(name,kind));
    }

    static void metadata(Config c) {
        require(c != null, "请填写指标配置");
        text(c.definition(),2000,"业务定义");
        text(c.department(),128,"主责部门");
        text(c.owner(),128,"业务负责人");
        text(c.techOwner(),128,"技术负责人");
        text(c.unit(),32,"单位");
        require(c.digits()!=null && c.digits()>=0 && c.digits()<=10,"小数位数应为 0 至 10");
    }

    Set<Ref> validate(Config c, DatasetModels.Dataset ds) {
        metadata(c);
        require(c.bindings()==null || c.bindings().isEmpty(),"基础指标不能引用其他指标");
        ds.config().fields().forEach(f -> fields.put(f.name(),f));
        ds.columns().forEach(col -> types.put(col.name(),col.type().toUpperCase(Locale.ROOT)));
        var calc = c.calculation();
        require(calc!=null && calc.mode()!=null,"请选择计算方式");
        if ("CUSTOM".equals(calc.mode())) {
            require(calc.function()==null && calc.field()==null,"自定义聚合只接受表达式");
            calculation=parse(text(calc.expression(),4000,"自定义聚合"),true);
        } else {
            require(calc.expression()==null,"当前模式不接受自定义表达式");
            if ("STANDARD".equals(calc.mode()))
                require(calc.function()!=null && (AGG.contains(calc.function()) ||
                        "COUNT DISTINCT".equals(calc.function())),"请选择标准聚合函数");
            else require("DIRECT".equals(calc.mode()) && calc.function()==null,"计算方式无效");
            use(text(calc.field(),256,"计算字段"),"CALC");
            String col=policy.identifier(calc.field());
            calculation="DIRECT".equals(calc.mode()) ? col : "COUNT DISTINCT".equals(calc.function())
                    ? "COUNT(DISTINCT "+col+")" : calc.function()+"("+col+")";
        }
        require(c.dimensions()!=null,"缺少分组设置");
        c.dimensions().forEach(f -> use(f,"GROUP"));
        if(c.trialFields()==null) fields.values().stream().filter(DatasetModels.Field::filter)
                .forEach(f -> use(f.name(),"TRIAL_FILTER"));
        else c.trialFields().forEach(f -> use(f,"TRIAL_FILTER"));
        var p = DatasetSource.partition(c.partition(),ds.columns());
        require(Objects.equals(ds.config().partition().column(),p.column()),"分区字段必须与数据集一致");
        if(p.column()!=null) use(p.column(),"PARTITION");
        if(refs.isEmpty())refs.add(new Ref("*","SOURCE"));
        fixed=filter(c.fixedFilter());
        return refs;
    }

    String calculation() { return calculation; }
    String fixed() { return fixed; }
    List<Object> params() { return List.copyOf(params); }
    String extra(Filter filter, Config config) {
        if(config.trialFields()!=null) trialAllowed=new HashSet<>(config.trialFields());
        return filter==null ? "" : filter(filter);
    }
    String bind(Object value) {
        require(params.size()<1000,"过滤参数过多");
        params.add(value);
        return "?";
    }

    private String filter(Filter f) {
        require(f!=null,"缺少固定过滤配置");
        if(f.manual()) {
            return f.sql()==null || f.sql().isBlank() ? "" : parse(text(f.sql(),4000,"过滤"),false);
        }
        require("AND".equals(f.join()) || "OR".equals(f.join()),"请选择匹配方式");
        require(f.rules()!=null && f.rules().size()<=100,"最多 100 条固定条件");
        var predicates=new StringJoiner(" "+f.join()+" ");
        for(var r:f.rules()) {
            require(r!=null && r.op()!=null,"过滤条件无效");
            use(r.id(),"FILTER");
            String col=policy.identifier(r.id());
            String type=types.get(r.id());
            boolean date=type.startsWith("DATE");
            String op=r.op();
            if(r.preset()!=null && !r.preset().isEmpty()) {
                require(date && op.equals("BETWEEN"),"动态日期只能用于日期区间");
                var range=period(r.preset(),today);
                predicates.add(dateRange(col,op,range[0],range[1]));
                continue;
            }
            if(Set.of("IS NULL","IS NOT NULL").contains(op)) {
                predicates.add(col+" "+op);
                continue;
            }
            require(OPS.contains(op) || Set.of("BETWEEN","CONTAINS","IN","NOT IN").contains(op),"过滤运算符无效");
            String value=text(r.value(),2000,"过滤值");
            if(op.equals("BETWEEN")) text(r.end(),256,"区间结束值");
            if(date) {
                try {
                    var from=LocalDate.parse(value);
                    predicates.add(dateRange(col,op,from,op.equals("BETWEEN")?LocalDate.parse(r.end()):from));
                } catch(DateTimeException e) { throw new IllegalArgumentException("请检查日期条件"); }
            } else if(op.equals("IN") || op.equals("NOT IN")) {
                var items=value.split("[,，]",-1);
                require(items.length<=100,"IN 最多 100 项");
                var values=new StringJoiner(", ");
                for(String item:items) values.add(typed(type,text(item,2000,"集合项")));
                predicates.add(col+" "+op+" ("+values+")");
            } else if(op.equals("CONTAINS")) predicates.add(col+" LIKE "+bind("%"+value+"%"));
            else predicates.add(col+" "+op+" "+typed(type,value)+(op.equals("BETWEEN")?" AND "+typed(type,r.end()):""));
        }
        return predicates.toString();
    }

    private String typed(String type,String value) {
        if(type.matches("(BIGINT|SMALLINT|TINYINT|INT|LARGEINT|DECIMAL|DOUBLE|FLOAT|NUMERIC).*")) {
            try { return bind(new BigDecimal(value)); }
            catch(NumberFormatException e) { throw new IllegalArgumentException("请填写有效数值"); }
        }
        if(type.startsWith("BOOL")) {
            require("true".equalsIgnoreCase(value)||"false".equalsIgnoreCase(value),"请选择是或否");
            return bind(Boolean.valueOf(value));
        }
        return bind(value);
    }

    static LocalDate[] period(String key, LocalDate today) {
        LocalDate month=today.withDayOfMonth(1), year=today.withDayOfYear(1);
        return switch(key) {
            case "本月" -> new LocalDate[]{month,today};
            case "上月" -> new LocalDate[]{month.minusMonths(1),month.minusDays(1)};
            case "今年" -> new LocalDate[]{year,today};
            case "去年" -> new LocalDate[]{year.minusYears(1),year.minusDays(1)};
            case "近30天" -> new LocalDate[]{today.minusDays(29),today};
            default -> throw new IllegalArgumentException("未知动态日期规则");
        };
    }

    private String dateRange(String col,String op,LocalDate from,LocalDate to) {
        require(!from.isAfter(to) && to.getYear()<9999,"请检查日期区间");
        LocalDate until=to.plusDays(1);
        return switch(op) {
            case "=", "BETWEEN" -> "("+col+" >= "+bind(from)+" AND "+col+" < "+bind(until)+")";
            case "!=", "<>" -> "("+col+" < "+bind(from)+" OR "+col+" >= "+bind(until)+")";
            case "<", ">=" -> col+" "+op+" "+bind(from);
            case "<=" -> col+" < "+bind(until);
            case ">" -> col+" >= "+bind(until);
            default -> throw new IllegalArgumentException("日期运算符无效");
        };
    }

    private boolean aggregate;
    private String parse(String sql, boolean calculation) {
        require(!sql.matches("(?s).*(;|--|#|/[*]).*"),"表达式不允许注释或多条语句");
        Expression expr;
        try {
            expr = CCJSqlParserUtil.parseExpression(sql,false);
        } catch (Exception e) {
            throw new IllegalArgumentException((calculation?"聚合":"固定过滤")+"表达式语法错误");
        }
        if (!calculation) require(predicate(expr), "固定过滤需要布尔条件");
        String result=visit(expr,calculation?"ROOT":"FILTER",0);
        if(calculation) require(aggregate,"自定义聚合必须包含聚合函数");
        return result;
    }

    private boolean predicate(Expression e) {
        if (e instanceof Parenthesis p) return predicate(p.getExpression());
        if (e instanceof NotExpression n) return predicate(n.getExpression());
        if (e instanceof BinaryExpression b) {
            String op = b.getStringExpression().toUpperCase(Locale.ROOT);
            if (op.equals("AND") || op.equals("OR")) return predicate(b.getLeftExpression()) && predicate(b.getRightExpression());
            return OPS.contains(op);
        }
        return e instanceof Between || e instanceof IsNullExpression || e instanceof InExpression;
    }

    private String visit(Expression e, String scope, int depth) {
        require(depth<32,"表达式嵌套过深");
        boolean filter = scope.equals("FILTER");
        int next = depth+1;
        if(e instanceof Parenthesis p) return visit(p.getExpression(),scope,next);
        else if(e instanceof Column col) {
            require(col.getTable()==null && !scope.equals("ROOT"),"不允许跨表或聚合外直接引用字段");
            String id=col.getColumnName().replace("`","");
            use(id,scope);
            return policy.identifier(id);
        } else if(e instanceof Function f) {
            String name=f.getName().toUpperCase(Locale.ROOT);
            boolean agg=AGG.contains(name);
            require(agg ? scope.equals("ROOT") : SCALAR.contains(name),"不支持该函数或嵌套位置："+name);
            require(f.getParameters()!=null && !f.getParameters().isEmpty() && f.getNamedParameters()==null
                    && f.getOrderByElements()==null && f.getAttribute()==null,"请检查函数参数");
            if(agg) aggregate=true;
            var args=new StringJoiner(", ");
            for(var arg:f.getParameters()) args.add(visit(arg,agg?"CALC":scope,next));
            return name+"("+(f.isDistinct()?"DISTINCT ":"")+args+")";
        } else if(e instanceof BinaryExpression b) {
            String op=b.getStringExpression().toUpperCase(Locale.ROOT);
            require(Set.of("+","-","*","/","%").contains(op) ||
                    filter && (OPS.contains(op) || op.equals("AND") || op.equals("OR")),"运算符不适用于当前表达式");
            if(b instanceof LikeExpression like) {
                require(like.getEscape()==null,"暂不支持 LIKE ESCAPE");
                if(like.isNot()) op="NOT LIKE";
            }
            return "("+visit(b.getLeftExpression(),scope,next)+" "+op+" "+visit(b.getRightExpression(),scope,next)+")";
        } else if(e instanceof CaseExpression c && scope.equals("CALC")) {
            require(c.getSwitchExpression()==null,"请使用 CASE WHEN 条件");
            var sql=new StringBuilder("CASE");
            for(var w:c.getWhenClauses()) {
                require(predicate(w.getWhenExpression()),"CASE WHEN 需要布尔条件");
                sql.append(" WHEN ").append(visit(w.getWhenExpression(),"FILTER",next))
                   .append(" THEN ").append(visit(w.getThenExpression(),scope,next));
            }
            if(c.getElseExpression()!=null) sql.append(" ELSE ").append(visit(c.getElseExpression(),scope,next));
            return sql.append(" END").toString();
        } else if(e instanceof SignedExpression s) return "("+s.getSign()+visit(s.getExpression(),scope,next)+")";
        else if(filter && e instanceof IsNullExpression n)
            return "("+visit(n.getLeftExpression(),scope,next)+(n.isNot()?" IS NOT NULL)":" IS NULL)");
        else if(filter && e instanceof NotExpression n) return "(NOT "+visit(n.getExpression(),scope,next)+")";
        else if(filter && e instanceof Between b) {
            return "("+visit(b.getLeftExpression(),scope,next)+(b.isNot()?" NOT BETWEEN ":" BETWEEN ")
                    +visit(b.getBetweenExpressionStart(),scope,next)+" AND "+visit(b.getBetweenExpressionEnd(),scope,next)+")";
        } else if(filter && e instanceof InExpression in && in.getRightExpression() instanceof ExpressionList<?> list) {
            require(!list.isEmpty() && list.size()<=100,"IN 允许 1 至 100 项");
            String left=visit(in.getLeftExpression(),scope,next);
            var args=new StringJoiner(", ");
            for(var arg:list) args.add(visit(arg,scope,next));
            return left+(in.isNot()?" NOT IN (":" IN (")+args+")";
        }
        if(e instanceof LongValue n) return bind(n.getBigIntegerValue());
        if(e instanceof DoubleValue n) return bind(new BigDecimal(n.toString()));
        if(e instanceof StringValue str) return bind(str.getNotExcapedValue());
        if(e instanceof NullValue) return "NULL";
        throw new IllegalArgumentException("仅支持单表表达式，不允许窗口、子查询或完整 SQL");
    }
}
