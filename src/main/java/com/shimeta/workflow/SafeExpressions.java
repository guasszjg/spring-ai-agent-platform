package com.shimeta.workflow;

import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionException;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「数据处理」节点的表达式：只读的 SpEL，不能调对象方法、不能引用类型和新建对象，
 * 只能用下面列出的函数。{{节点.字段}} 先换成变量再求值。
 */
public final class SafeExpressions {

    public static final int MAX_LENGTH = 500;
    static final int MAX_RESULT = 8192;
    /** 正则匹配可能卡死线程，不开放 */
    private static final Pattern MATCHES = Pattern.compile("\\bmatches\\b");
    private static final SpelExpressionParser PARSER = new SpelExpressionParser();

    private SafeExpressions() {
    }

    public static String check(String expression) {
        if (expression == null || expression.isBlank()) {
            return "表达式不能为空";
        }
        if (expression.length() > MAX_LENGTH) {
            return "表达式最多 " + MAX_LENGTH + " 字";
        }
        if (MATCHES.matcher(expression).find()) {
            return "不支持 matches";
        }
        try {
            PARSER.parseExpression(WorkflowDefinition.REFERENCE.matcher(expression).replaceAll("#v"));
            return null;
        } catch (ExpressionException | IllegalArgumentException e) {
            return "表达式写错了";
        }
    }

    static Object evaluate(String expression, Function<String, Object> lookup) {
        String problem = check(expression);
        if (problem != null) {
            throw new IllegalArgumentException(problem);
        }
        List<Object> values = new ArrayList<>();
        Matcher m = WorkflowDefinition.REFERENCE.matcher(expression);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            values.add(lookup.apply(m.group(1) + "." + m.group(2)));
            m.appendReplacement(out, "#v" + (values.size() - 1));
        }
        m.appendTail(out);
        SimpleEvaluationContext context = SimpleEvaluationContext.forReadOnlyDataBinding().build();
        for (int i = 0; i < values.size(); i++) {
            context.setVariable("v" + i, values.get(i));
        }
        for (var method : Functions.class.getDeclaredMethods()) {
            if (java.lang.reflect.Modifier.isStatic(method.getModifiers()) && !method.isSynthetic()) {
                context.setVariable(method.getName(), method);
            }
        }
        Expression parsed = PARSER.parseExpression(out.toString());
        Object result = parsed.getValue(context);
        if (result != null && String.valueOf(result).length() > MAX_RESULT) {
            throw new IllegalArgumentException("结果太长");
        }
        return result;
    }

    /** 表达式里能用的函数：#upper(x)、#join(list, '、') 等 */
    public static final class Functions {
        private Functions() {
        }

        public static String upper(Object s) {
            return text(s).toUpperCase();
        }

        public static String lower(Object s) {
            return text(s).toLowerCase();
        }

        public static String trim(Object s) {
            return text(s).strip();
        }

        public static int len(Object s) {
            return s instanceof List<?> l ? l.size() : text(s).length();
        }

        public static String sub(Object s, int from, int to) {
            String t = text(s);
            int a = Math.max(0, Math.min(from, t.length()));
            return t.substring(a, Math.max(a, Math.min(to, t.length())));
        }

        public static String replace(Object s, String find, String with) {
            String t = text(s);
            if (find == null || find.isEmpty()) {
                return t;
            }
            if (with != null && with.length() > find.length()
                    && (long) t.length() / find.length() * (with.length() - find.length()) > MAX_RESULT) {
                throw new IllegalArgumentException("结果太长");
            }
            return t.replace(find, with == null ? "" : with);
        }

        public static List<String> split(Object s, String separator) {
            return separator == null || separator.isEmpty() ? List.of(text(s))
                    : List.of(text(s).split(Pattern.quote(separator), 100));
        }

        public static String join(Object list, String separator) {
            if (!(list instanceof List<?> l)) {
                return text(list);
            }
            return String.join(separator == null ? "" : separator, l.stream().limit(100).map(Functions::text).toList());
        }

        public static BigDecimal number(Object s) {
            try {
                return new BigDecimal(text(s).strip());
            } catch (NumberFormatException e) {
                return BigDecimal.ZERO;
            }
        }

        public static BigDecimal sum(Object list) {
            if (!(list instanceof List<?> l)) {
                return number(list);
            }
            return l.stream().limit(1000).map(Functions::number).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        public static BigDecimal round(Object value, int digits) {
            return number(value).setScale(Math.max(0, Math.min(digits, 8)), RoundingMode.HALF_UP);
        }

        private static String text(Object value) {
            return value == null ? "" : String.valueOf(value);
        }
    }
}
