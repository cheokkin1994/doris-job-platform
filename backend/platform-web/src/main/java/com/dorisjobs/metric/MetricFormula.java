package com.dorisjobs.metric;

import static com.dorisjobs.sql.SqlPolicy.require;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Only numeric literals, metric placeholders, arithmetic and named scalar functions. */
final class MetricFormula {
    private static final Pattern TOKEN=Pattern.compile("\\$\\{[A-Za-z][A-Za-z0-9_]{0,63}\\}|[0-9]+(?:\\.[0-9]+)?|[A-Za-z0-9_]+|[-+*/(),]");
    private final List<String> tokens=new ArrayList<>();
    private final Function<String,String> resolve;
    private int pos,depth;

    static String compile(String text,Function<String,String> resolve) {
        var parser=new MetricFormula(MetricRules.text(text,2000,"衍生公式"),resolve);
        String sql=parser.expression(0);
        require(parser.pos==parser.tokens.size(),"衍生公式有多余内容");
        return sql;
    }
    private MetricFormula(String text,Function<String,String> resolve) {
        this.resolve=resolve;
        var matcher=TOKEN.matcher(text);
        int end=0;
        while(matcher.find()) {
            require(text.substring(end,matcher.start()).isBlank() && tokens.size()<256,"公式过长或包含不支持的符号");
            tokens.add(matcher.group());
            end=matcher.end();
        }
        require(text.substring(end).isBlank(),"公式包含不支持的符号");
    }
    private String peek(){return pos<tokens.size()?tokens.get(pos):"";}
    private void expect(String token){require(peek().equals(token),"公式缺少 "+token);pos++;}
    private String expression(int min) {
        require(++depth<=32,"公式嵌套过深");
        String t=peek();
        require(!t.isEmpty(),"衍生公式不完整");
        pos++;
        String value;
        if(t.startsWith("$")) value=resolve.apply(t.substring(2,t.length()-1).toUpperCase(Locale.ROOT));
        else if(Character.isDigit(t.charAt(0))) value=t;
        else if(t.equals("(")){value=expression(0);expect(")");}
        else if(t.equals("-")||t.equals("+")) value="("+t+expression(3)+")";
        else {
            String fn=t.toUpperCase(Locale.ROOT);
            require(Set.of("ABS","ROUND","NULLIF","COALESCE","IFNULL","FLOOR","CEIL").contains(fn),"不支持的衍生函数 "+fn);
            expect("(");
            List<String> args=new ArrayList<>();
            args.add(expression(0));
            while(peek().equals(",")){pos++;args.add(expression(0));}
            expect(")");
            value=fn+"("+String.join(", ",args)+")";
        }
        while(true) {
            var op=peek();
            int precedence=switch(op){case "+","-" -> 1; case "*","/" -> 2; default -> -1;};
            if(precedence<min) break;
            pos++;
            var right=expression(precedence+1);
            value=op.equals("/")?"("+value+" * 1.0 / NULLIF("+right+", 0))":"("+value+" "+op+" "+right+")";
        }
        depth--;
        return value;
    }
}
