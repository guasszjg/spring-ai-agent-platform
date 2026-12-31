package com.shimeta.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 从用户的一句话里填表单字段。只按规则认，不调模型。 */
public final class FormParser {

    public static final List<String> KINDS = List.of("text", "number", "phone", "date", "choice");
    private static final Pattern PHONE = Pattern.compile("\\+?\\d[\\d-]{5,18}\\d");
    private static final Pattern NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?");
    private static final Pattern DATE = Pattern.compile(
            "(\\d{4}[-/.年])?\\d{1,2}[-/.月]\\d{1,2}[日号]?|今天|明天|后天|大后天|(下|本|这)?(周|星期)[一二三四五六日天]");
    private static final List<String> CANCEL = List.of("取消", "退出", "算了", "不填了", "cancel");
    private static final int MAX_VALUE = 500;

    /** values 是这句话里填上的；invalid 是写了但格式不对的字段名称 */
    public record Parsed(Map<String, String> values, List<String> invalid) {
    }

    private FormParser() {
    }

    public static boolean cancelled(String message) {
        String s = message == null ? "" : message.strip().replaceAll("[。.!！]+$", "").toLowerCase();
        return CANCEL.contains(s);
    }

    /**
     * 认两种写法：「名称：值」按名称对应；不带名称时，只差一个字段就把整句当它的值，
     * 否则按逗号或换行分段，手机号、日期、数字按格式认，剩下的段数和剩下的字段数一样才按顺序填。
     *
     * @param missing 还没填的字段
     */
    public static Parsed parse(List<Map<?, ?>> fields, List<Map<?, ?>> missing, String message) {
        Map<String, String> values = new LinkedHashMap<>();
        List<String> invalid = new ArrayList<>();
        String text = message == null ? "" : message.strip();
        List<String> rest = new ArrayList<>();
        // 明显是在问问题，不当成填表
        if (!text.matches("(?s).*[:：=＝].*") && text.matches("(?s).*([？?]|吗|呢|怎么|多少|哪里|哪儿|什么|几点).*")) {
            return new Parsed(values, invalid);
        }
        for (String part : text.split("[\\n\\r；;，,]+")) {
            if (part.isBlank()) {
                continue;
            }
            Map<?, ?> field = null;
            String value = null;
            int colon = Math.max(part.indexOf('：'), -1);
            for (char separator : new char[]{':', '=', '＝'}) {
                int at = part.indexOf(separator);
                if (at >= 0 && (colon < 0 || at < colon)) {
                    colon = at;
                }
            }
            if (colon > 0) {
                String label = part.substring(0, colon).strip();
                field = fields.stream()
                        .filter(f -> label.equals(String.valueOf(f.get("label"))) || label.equals(String.valueOf(f.get("name"))))
                        .findFirst().orElse(null);
                value = part.substring(colon + 1).strip();
            }
            if (field == null) {
                rest.add(part.strip());
                continue;
            }
            put(field, value, values, invalid);
        }
        List<Map<?, ?>> open = new ArrayList<>(missing.stream()
                .filter(f -> !values.containsKey(String.valueOf(f.get("name")))
                        && !invalid.contains(String.valueOf(f.get("label")))).toList());
        if (rest.isEmpty() || open.isEmpty()) {
            return new Parsed(values, invalid);
        }
        if (open.size() == 1 && values.isEmpty() && invalid.isEmpty()) {
            put(open.get(0), text, values, invalid);
            return new Parsed(values, invalid);
        }
        // 格式明确的先认走
        for (String kind : List.of("phone", "date", "choice", "number")) {
            for (Map<?, ?> f : List.copyOf(open)) {
                if (!kind.equals(kind(f))) {
                    continue;
                }
                for (String part : List.copyOf(rest)) {
                    String value = valid(f, part);
                    if (value != null) {
                        values.put(String.valueOf(f.get("name")), value);
                        open.remove(f);
                        rest.remove(part);
                        break;
                    }
                }
            }
        }
        List<Map<?, ?>> words = open.stream().filter(f -> "text".equals(kind(f))).toList();
        if (!words.isEmpty() && words.size() == rest.size()) {
            for (int i = 0; i < words.size(); i++) {
                put(words.get(i), rest.get(i), values, invalid);
            }
        }
        return new Parsed(values, invalid);
    }

    private static void put(Map<?, ?> field, String value, Map<String, String> values, List<String> invalid) {
        String accepted = valid(field, value);
        if (accepted != null) {
            values.put(String.valueOf(field.get("name")), accepted);
        } else if (value != null && !value.isBlank()) {
            invalid.add(String.valueOf(field.get("label")));
        }
    }

    private static String kind(Map<?, ?> field) {
        return field.get("kind") instanceof String s ? s : "text";
    }

    /** 合格返回规整后的值，否则返回 null */
    private static String valid(Map<?, ?> field, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String s = value.strip();
        return switch (kind(field)) {
            case "number" -> NUMBER.matcher(s).matches() ? s : null;
            case "phone" -> PHONE.matcher(s.replace(" ", "")).matches() ? s.replace(" ", "") : null;
            case "date" -> DATE.matcher(s).matches() ? s : null;
            case "choice" -> choice(field, s);
            default -> s.length() > MAX_VALUE ? s.substring(0, MAX_VALUE) : s;
        };
    }

    /** 可填的项，逗号分开写 */
    public static List<String> choices(Map<?, ?> field) {
        if (!(field.get("choices") instanceof String s)) {
            return List.of();
        }
        return java.util.Arrays.stream(s.split("[,，、\\n]+")).map(String::strip).filter(c -> !c.isEmpty()).toList();
    }

    private static String choice(Map<?, ?> field, String value) {
        List<String> choices = choices(field);
        if (value.matches("\\d{1,2}")) {
            int index = Integer.parseInt(value) - 1;
            if (index >= 0 && index < choices.size()) {
                return choices.get(index);
            }
        }
        return choices.stream().filter(c -> c.equalsIgnoreCase(value)).findFirst().orElse(null);
    }
}
