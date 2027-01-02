package com.shimeta.rag.deep;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 不调模型的问题分析：问候、条件词、并列、比较、枚举。只用通用词，不写行业词 */
public final class QueryAnalyzer {

    /** @param conditions 问题里要另外确认的条件，已去掉空格 */
    public record Analysis(QueryShape shape, boolean chitchat, List<String> conditions) {
    }

    private static final Pattern CHITCHAT = Pattern.compile(
            "^(你好|您好|嗨|hi|hello|hey|在吗|在不在|有人吗|早|早安|早上好|中午好|下午好|晚上好|晚安|谢谢|多谢|感谢|再见|拜拜|哈哈+|辛苦了|没事|不用了|"
                    + "你是谁|你能做什么|介绍一下你自己|你有什么功能)[！!。.?？~～\\s]*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern COMPARE = Pattern.compile("区别|不同|对比|相比|比较|哪个好|哪个更|哪一个更|\\bvs\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ENUM = Pattern.compile("有哪些|哪些|哪几|几家|几个|几种|多少家|多少个|列出|列一下|全部|所有");
    private static final Pattern QUESTION = Pattern.compile("吗$|呢$|么$|怎么|如何|多少|多久|什么|哪|几[点天年个元分月号时层楼]|能不能|可不可以|有没有|是否");
    private static final Pattern COMPOUND = Pattern.compile("和|以及|分别|、|并且|还有|同时");

    private static final String NUMBER = "[0-9０-９]+(?:\\.[0-9]+)?|[零一二两三四五六七八九十百千万]+(?=[元楼层点天月年个岁折次米号分钟小])";
    private static final List<Pattern> CONDITIONS = List.of(
            // 型号、版本号
            Pattern.compile("[A-Za-z]+[-_]?\\d+[A-Za-z0-9.-]*|[Vv]\\d+(?:\\.\\d+)*"),
            // 数字带单位
            Pattern.compile("(?:" + NUMBER + ")(?:元|块|楼|层|点|天|月|年|个|岁|折|次|米|号|分钟|小时|%)?"),
            // 时间
            Pattern.compile("今天|明天|后天|昨天|周末|周[一二三四五六日天]|节假日|工作日|寒假|暑假|春节|国庆|晚上|早上"),
            // 否定
            Pattern.compile("除了[^，,。？?]{1,8}|不含|不带|不要|不能|不可以|没有|非会员|未[满成]"));
    /** 追加的一问：「电影票也一样吗」「那停车呢」 */
    private static final Pattern FOLLOW = Pattern.compile(
            "^(?:那么|那|如果是|要是|假如是)?(.{2,12}?)(?:是不是也|是否也|也是|也一样|也能|也可以|也算|同样|呢)");

    private QueryAnalyzer() {
    }

    public static Analysis analyze(String question) {
        String q = question == null ? "" : question.strip();
        if (CHITCHAT.matcher(q).matches()) {
            return new Analysis(QueryShape.SIMPLE, true, List.of());
        }
        String compact = compact(q);
        LinkedHashSet<String> conditions = new LinkedHashSet<>();
        String rest = compact;
        for (Pattern p : CONDITIONS) {
            Matcher m = p.matcher(rest);
            StringBuilder left = new StringBuilder();
            while (m.find()) {
                conditions.add(m.group());
                // 型号里的数字不再单独算一个条件
                m.appendReplacement(left, " ");
            }
            m.appendTail(left);
            rest = left.toString();
        }
        String[] clauses = compact.split("[，,。；;？?！!]");
        for (int i = 1; i < clauses.length; i++) {
            Matcher m = FOLLOW.matcher(clauses[i]);
            if (m.find()) {
                conditions.add(m.group(1));
            }
        }
        QueryShape shape = COMPARE.matcher(q).find() ? QueryShape.COMPARE
                : ENUM.matcher(q).find() ? QueryShape.ENUM
                : COMPOUND.matcher(q).find() || questions(clauses) > 1 ? QueryShape.COMPOUND
                : QueryShape.SIMPLE;
        return new Analysis(shape, false, new ArrayList<>(conditions));
    }

    /** 逗号隔开的问句有几个。「那某某也一样吗」这类追问按条件处理，不算 */
    private static long questions(String[] clauses) {
        return java.util.Arrays.stream(clauses)
                .filter(c -> QUESTION.matcher(c).find() && !FOLLOW.matcher(c).find()).count();
    }

    /** 问题里有、给定资料文字里没有的条件 */
    public static List<String> uncovered(List<String> conditions, List<String> texts) {
        StringBuilder all = new StringBuilder();
        texts.stream().filter(t -> t != null).forEach(t -> all.append(canonical(t)).append('\n'));
        String covered = all.toString();
        return conditions.stream().filter(c -> !covered.contains(canonical(c))).toList();
    }

    private static final Pattern FLOOR = Pattern.compile("(?:(?<![a-z0-9])l(\\d{1,2})(?![a-z0-9])|(?<![a-z0-9])(\\d{1,2})f(?![a-z0-9])|(\\d{1,2})[楼层])");
    private static final String DIGITS = "零一二三四五六七八九";

    /** 比较条件用：同一层的不同写法（三楼、3层、L3、3F）归成一种 */
    static String canonical(String s) {
        String t = compact(s);
        StringBuilder sb = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            int n = c == '两' ? 2 : DIGITS.indexOf(c);
            // 只换紧挨着「楼、层」的单个中文数字，「十三层」这类不动
            boolean floor = n > 0 && i + 1 < t.length() && "楼层".indexOf(t.charAt(i + 1)) >= 0
                    && (i == 0 || t.charAt(i - 1) != '十');
            sb.append(floor ? String.valueOf(n) : String.valueOf(c));
        }
        return FLOOR.matcher(sb).replaceAll(m -> (m.group(1) != null ? m.group(1)
                : m.group(2) != null ? m.group(2) : m.group(3)) + "f");
    }

    static String compact(String s) {
        return s.replaceAll("[\\s　]+", "").toLowerCase(Locale.ROOT);
    }
}