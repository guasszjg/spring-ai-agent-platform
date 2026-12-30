package com.shimeta.workflow;

import java.time.LocalDate;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 参数提取节点的规则：能用规则取到的就不调模型 */
public final class Extractors {

    public static final Set<String> KINDS = Set.of("choice", "number", "phone", "plate", "date", "custom");

    private static final Pattern CHOICE = Pattern.compile(
            "^(?:我?(?:想|要|就)?(?:去|选|看)?)?第?([0-9]{1,2}|[一二两三四五六七八九十])(?:个|家|号|项)?(?:吧|呀|啊)?$");
    private static final Pattern NUMBER = Pattern.compile("-?\\d+(?:\\.\\d+)?");
    private static final Pattern CHINESE_NUMBER = Pattern.compile("[零一二两三四五六七八九十百]+");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    private static final Pattern PLATE = Pattern.compile(
            "[京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼使领][A-Z][A-Z0-9]{4,6}[挂学警港澳]?");
    private static final Pattern DATE = Pattern.compile("(20\\d{2})[-/年.](\\d{1,2})[-/月.](\\d{1,2})日?");

    private Extractors() {
    }

    /** 按类型提取；取不到返回 null。custom 没有规则 */
    public static Object extract(String kind, String text) {
        String s = text == null ? "" : text.strip();
        return switch (kind) {
            case "choice" -> {
                int n = choice(s);
                yield n < 0 ? null : n + 1;
            }
            case "number" -> number(s);
            case "phone" -> first(PHONE, s);
            case "plate" -> first(PLATE, s.replaceAll("[\\s·•.-]", "").toUpperCase(Locale.ROOT));
            case "date" -> date(s);
            default -> null;
        };
    }

    /** “第二个”“2”“选3” → 从 0 开始的序号，认不出返回 -1 */
    public static int choice(String message) {
        String s = message == null ? "" : message.replaceAll("[\\s，。！？,.!?]", "");
        Matcher m = CHOICE.matcher(s);
        if (!m.matches()) {
            return -1;
        }
        String n = m.group(1);
        if (Character.isDigit(n.charAt(0))) {
            return Integer.parseInt(n) - 1;
        }
        return "两".equals(n) ? 1 : "一二三四五六七八九十".indexOf(n);
    }

    private static String first(Pattern pattern, String s) {
        Matcher m = pattern.matcher(s);
        return m.find() ? m.group() : null;
    }

    private static Object number(String s) {
        Matcher m = NUMBER.matcher(s);
        if (m.find()) {
            String n = m.group();
            return n.contains(".") || n.length() > 15 ? new java.math.BigDecimal(n) : Long.valueOf(n);
        }
        Matcher c = CHINESE_NUMBER.matcher(s);
        if (!c.find()) {
            return null;
        }
        long total = 0;
        long digit = 0;
        for (char ch : c.group().toCharArray()) {
            if (ch == '百') {
                total += Math.max(1, digit) * 100;
                digit = 0;
            } else if (ch == '十') {
                total += Math.max(1, digit) * 10;
                digit = 0;
            } else {
                digit = ch == '两' ? 2 : "零一二三四五六七八九".indexOf(ch);
            }
        }
        return total + digit;
    }

    private static String date(String s) {
        LocalDate today = LocalDate.now();
        if (s.contains("后天")) {
            return today.plusDays(2).toString();
        }
        if (s.contains("明天")) {
            return today.plusDays(1).toString();
        }
        if (s.contains("今天")) {
            return today.toString();
        }
        Matcher m = DATE.matcher(s);
        if (!m.find()) {
            return null;
        }
        try {
            return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)))
                    .toString();
        } catch (java.time.DateTimeException e) {
            return null;
        }
    }
}
