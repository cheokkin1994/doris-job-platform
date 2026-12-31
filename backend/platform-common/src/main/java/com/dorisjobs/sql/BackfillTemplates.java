package com.dorisjobs.sql;

import java.util.*;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.select.*;

/** Suggests a date template only for a recognized date-column equality, never a blind text replacement. */
public final class BackfillTemplates {
    /** 工具类不允许外部创建实例。 */
    private BackfillTemplates(){}
    /** 基于 SQL 语法树建议单日日期参数；无法安全识别时保留原 SQL 供人工修改。 */
    public static String suggest(String sql,String dateColumn){
        if(sql.contains("${dt}")||sql.contains("${start_dt}"))return sql;
        try{
            Select select=(Select)CCJSqlParserUtil.parse(sql);boolean[] changed={false};
            transform(select,dateColumn,changed);
            return changed[0]?select.toString().replace("'__platform_backfill_date__'","${dt}"):sql;
        }catch(Exception ignored){return sql;}
    }
    /** 递归访问查询、CTE、联合查询及子查询，只改写识别到的日期等值条件。 */
    private static void transform(Select select,String column,boolean[] changed){
        if(select.getWithItemsList()!=null)for(WithItem item:select.getWithItemsList())transform(item.getSelect(),column,changed);
        if(select instanceof ParenthesedSelect p)transform(p.getSelect(),column,changed);
        else if(select instanceof SetOperationList set)for(Select child:set.getSelects())transform(child,column,changed);
        else if(select instanceof PlainSelect plain){
            if(plain.getFromItem() instanceof ParenthesedSelect nested)transform(nested.getSelect(),column,changed);
            if(plain.getWhere()!=null)plain.getWhere().accept(new ExpressionVisitorAdapter(){
                /** 处理等值条件中的业务日期表达式，避免替换普通字符串或无关函数。 */
                @Override public void visit(EqualsTo eq){
                    if(eq.getLeftExpression() instanceof Column c&&c.getColumnName().replace("`","").equalsIgnoreCase(column)){
                        String rhs=eq.getRightExpression().toString().replaceAll("\\s+","").toUpperCase(Locale.ROOT);
                        if(Set.of("CURRENT_DATE","CURRENT_DATE()","CURDATE()","DATE_SUB(CURRENT_DATE(),INTERVAL1DAY)").contains(rhs)){
                            eq.setRightExpression(new StringValue("__platform_backfill_date__"));changed[0]=true;
                        }
                    }
                    super.visit(eq);
                }
            });
        }
    }
}
