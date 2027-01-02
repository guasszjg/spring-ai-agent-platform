package com.shimeta.service.entity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从文档文字里解析结构化记录：「【名称】字段：值；字段：值；…」。
 * <ul>
 *   <li>至少有两个「字段：值」才算一条记录（排除「【业务问题】…【标准解答】…」、汇总标题、话术等）；</li>
 *   <li>字段名 1～8 个字，不含句号、问号；值去掉末尾的句号；</li>
 *   <li>PDF 换行会把词拆开（「火锅、涮\n肉」），先把中文之间的换行去掉再解析。</li>
 * </ul>
 * 只保留「成批出现」的记录：一条记录至少有两个字段名在本文档的记录里各出现 {@value #MIN_REPEAT} 次以上
 * （商户目录、型号清单都是同一套字段反复出现；操作手册里偶尔出现的「【应用设置】注意：…；备注：…」不算）。
 * 不调用模型，同样的文字解析结果总是一样。
 */
public final class EntityParser {

    private EntityParser() {
    }

    /** 一条记录：名称、分类（「分类 / 类别 / 类型」字段）、全部字段 */
    public record Record(String name, String category, Map<String, String> fields) {
    }

    static final int MIN_FIELDS = 2;
    static final int MIN_REPEAT = 5;
    static final int MAX_KEY = 8;
    static final int MAX_NAME = 60;
    private static final Pattern HEAD = Pattern.compile("【([^【】\\n]{1," + MAX_NAME + "})】");
    private static final Pattern PAIR_SPLIT = Pattern.compile("[；;]");
    private static final List<String> CATEGORY_KEYS = List.of("分类", "类别", "类型", "所属分类");

    public static List<Record> parse(String text) {
        List<Record> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        String s = joinLines(text);
        Matcher m = HEAD.matcher(s);
        List<int[]> heads = new ArrayList<>();
        while (m.find()) {
            heads.add(new int[]{m.start(), m.end()});
        }
        for (int i = 0; i < heads.size(); i++) {
            String name = s.substring(heads.get(i)[0] + 1, heads.get(i)[1] - 1).strip();
            int bodyEnd = i + 1 < heads.size() ? heads.get(i + 1)[0] : s.length();
            Map<String, String> fields = fields(s.substring(heads.get(i)[1], bodyEnd));
            if (fields.size() < MIN_FIELDS || name.isEmpty()) {
                continue;
            }
            String category = null;
            for (String k : CATEGORY_KEYS) {
                if (fields.containsKey(k)) {
                    category = fields.get(k);
                    break;
                }
            }
            out.add(new Record(name, category, fields));
        }
        return repeated(out);
    }

    /** 原文里的一段；record 为 null 表示这段不是一条记录 */
    public record Segment(Record record, String text) {
    }

    /**
     * 按【名称】把一段文字切开，不丢字。单个片段里凑不够 {@link #MIN_REPEAT} 条，所以这里不做成批过滤。
     */
    public static List<Segment> segments(String text) {
        List<Segment> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        String s = joinLines(text);
        Matcher m = HEAD.matcher(s);
        List<int[]> heads = new ArrayList<>();
        while (m.find()) {
            heads.add(new int[]{m.start(), m.end()});
        }
        int first = heads.isEmpty() ? s.length() : heads.get(0)[0];
        if (!s.substring(0, first).isBlank()) {
            out.add(new Segment(null, s.substring(0, first).strip()));
        }
        for (int i = 0; i < heads.size(); i++) {
            int end = i + 1 < heads.size() ? heads.get(i + 1)[0] : s.length();
            String name = s.substring(heads.get(i)[0] + 1, heads.get(i)[1] - 1).strip();
            Map<String, String> fields = fields(s.substring(heads.get(i)[1], end));
            Record r = fields.size() < MIN_FIELDS || name.isEmpty() ? null : new Record(name, null, fields);
            out.add(new Segment(r, s.substring(heads.get(i)[0], end).strip()));
        }
        return out;
    }

    /** 只留下字段成批出现的记录 */
    static List<Record> repeated(List<Record> records) {
        Map<String, Integer> keyCount = new java.util.HashMap<>();
        for (Record r : records) {
            for (String k : r.fields().keySet()) {
                keyCount.merge(k, 1, Integer::sum);
            }
        }
        List<Record> out = new ArrayList<>();
        for (Record r : records) {
            long common = r.fields().keySet().stream().filter(k -> keyCount.getOrDefault(k, 0) >= MIN_REPEAT).count();
            if (common >= MIN_FIELDS) {
                out.add(r);
            }
        }
        return out;
    }

    static Map<String, String> fields(String body) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String part : PAIR_SPLIT.split(body)) {
            String p = part.strip();
            int colon = indexOfColon(p);
            if (colon <= 0 || colon > MAX_KEY) {
                continue;
            }
            String key = p.substring(0, colon).strip();
            if (key.isEmpty() || key.matches(".*[。？?！!，,].*")) {
                continue;
            }
            String value = p.substring(colon + 1).strip();
            // 记录最后一个字段后常跟句号和别的文字（下一段说明），只取句号前
            int stop = value.indexOf('。');
            if (stop >= 0) {
                value = value.substring(0, stop).strip();
            }
            if (!value.isEmpty() && value.length() <= 300) {
                fields.putIfAbsent(key, value);
            }
        }
        return fields;
    }

    private static int indexOfColon(String p) {
        int a = p.indexOf('：');
        int b = p.indexOf(':');
        // 「营业时间：10:00–22:00」：取第一个中文冒号；只有英文冒号时用英文的，但值像时间的不算字段名分隔
        if (a >= 0) {
            return a;
        }
        if (b > 0 && !(b + 1 < p.length() && Character.isDigit(p.charAt(b + 1)) && b > 0 && Character.isDigit(p.charAt(b - 1)))) {
            return b;
        }
        return -1;
    }

    /** 中文（及中文标点）之间的换行去掉，其他换行换成空格 */
    static String joinLines(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r') {
                continue;
            }
            if (c == '\n') {
                char prev = sb.isEmpty() ? ' ' : sb.charAt(sb.length() - 1);
                char next = i + 1 < text.length() ? text.charAt(i + 1) : ' ';
                // 英文单词之间的换行换成空格（「NEED Korean\ncuisine」），其他（中文、数字、标点）直接接上（「10:\n00」）
                if (isAsciiLetter(prev) && isAsciiLetter(next)) {
                    sb.append(' ');
                }
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static boolean isAsciiLetter(char c) {
        return c < 128 && Character.isLetter(c);
    }

    /** 名称去重键：小写，去掉空白和常见分隔符 */
    public static String nameKey(String name) {
        if (name == null) {
            return "";
        }
        return name.toLowerCase(Locale.ROOT).replaceAll("[\\s·・•\\-_.，,、（）()]", "");
    }
}
