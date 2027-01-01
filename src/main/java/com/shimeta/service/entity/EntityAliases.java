package com.shimeta.service.entity;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 条目别名（v4.0 步骤 00）：字段名里带「英文名、别名、简称」等词的，值拆开当别名。
 * 匹配时忽略大小写、全半角、空格和「. · -」；拉丁字母的别名只按整词匹配（「HH」不会命中「HHK」）。不调用模型。
 */
public final class EntityAliases {

    private EntityAliases() {
    }

    /** 默认的别名字段词：字段名包含其中任一个就算。知识库可以改 */
    public static final String DEFAULT_KEYS = "英文名,别名,简称,又名,相关说法";

    private static final Pattern VALUE_SPLIT = Pattern.compile("[、,，/；;]");
    private static final Pattern IGNORED = Pattern.compile("[\\s.·・•\\-—_]+");
    private static final Pattern LATIN = Pattern.compile("[a-z0-9&'+]+");
    static final int MAX_ALIASES = 12;
    static final int MAX_LENGTH = 40;
    /** 错别字候选只看这么长以上的名称，太短的几乎什么都能对上 */
    static final int TYPO_MIN_LENGTH = 3;

    /** 知识库配置的字段词；空的用默认值 */
    public static List<String> keys(String configured) {
        String s = configured == null || configured.isBlank() ? DEFAULT_KEYS : configured;
        List<String> out = new ArrayList<>();
        for (String k : VALUE_SPLIT.split(s)) {
            if (!k.isBlank()) {
                out.add(k.strip());
            }
        }
        return out;
    }

    public static boolean isAliasKey(String field, List<String> keys) {
        return field != null && keys.stream().anyMatch(field::contains);
    }

    /** 从一条记录的字段里取别名：去掉和标准名相同的、太短太长的、像句子的 */
    public static List<String> extract(String name, Map<String, String> fields, List<String> keys) {
        Map<String, String> out = new LinkedHashMap<>();
        String self = matchKey(name);
        for (Map.Entry<String, String> f : fields.entrySet()) {
            if (!isAliasKey(f.getKey(), keys) || f.getValue() == null) {
                continue;
            }
            for (String part : VALUE_SPLIT.split(f.getValue())) {
                String a = part.strip();
                String k = matchKey(a);
                if (k.length() < 2 || a.length() > MAX_LENGTH || k.equals(self) || a.matches(".*[。？?！!：:].*")
                        || out.size() >= MAX_ALIASES) {
                    continue;
                }
                out.putIfAbsent(k, a);
            }
        }
        return new ArrayList<>(out.values());
    }

    /** 比较用的写法：全角转半角、小写、去掉空格和「. · -」等 */
    public static String matchKey(String s) {
        if (s == null) {
            return "";
        }
        return IGNORED.matcher(Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)).replaceAll("");
    }

    public static boolean latinOnly(String s) {
        return LATIN.matcher(matchKey(s)).matches();
    }

    /** 文字里有没有提到这个名称：拉丁字母的按整词，其他按包含 */
    public static boolean mentions(String text, String alias) {
        String key = matchKey(alias);
        if (key.length() < 2 || text == null) {
            return false;
        }
        if (!LATIN.matcher(key).matches()) {
            return matchKey(text).contains(key);
        }
        StringBuilder p = new StringBuilder("(?<![a-z0-9])");
        for (int i = 0; i < key.length(); i++) {
            p.append(i == 0 ? "" : "[\\s.·・•\\-—_]*").append(Pattern.quote(String.valueOf(key.charAt(i))));
        }
        p.append("(?![a-z0-9])");
        return Pattern.compile(p.toString())
                .matcher(Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)).find();
    }

    /** 错别字候选：问题里写的和某个名称只差一个字。written 是问题里的写法，name 是资料里的标准名 */
    public record Typo(String written, String name) {
    }

    /**
     * @param names 名称或别名 → 标准名
     * @return 问题里已经写对了任一名称时返回空（不猜）
     */
    public static List<Typo> typos(String query, Map<String, String> names, int limit) {
        List<Typo> out = new ArrayList<>();
        String q = matchKey(query);
        if (q.isEmpty() || mentionsAny(query, names.keySet())) {
            return out;
        }
        for (Map.Entry<String, String> n : names.entrySet()) {
            String key = matchKey(n.getKey());
            if (key.length() < TYPO_MIN_LENGTH || LATIN.matcher(key).matches() && key.length() < 4) {
                continue;
            }
            String written = near(q, key);
            if (written != null && out.stream().noneMatch(t -> t.name().equals(n.getValue()))) {
                out.add(new Typo(written, n.getValue()));
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    private static boolean mentionsAny(String query, Collection<String> names) {
        return names.stream().anyMatch(n -> mentions(query, n));
    }

    /** 问题里编辑距离为 1 的那一段；没有返回 null。先试等长（写错一个字），再试少字、多字 */
    private static String near(String q, String key) {
        for (int len : new int[]{key.length(), key.length() - 1, key.length() + 1}) {
            for (int i = 0; i + len <= q.length(); i++) {
                String part = q.substring(i, i + len);
                if (withinOne(part, key)) {
                    return part;
                }
            }
        }
        return null;
    }

    static boolean withinOne(String a, String b) {
        if (a.equals(b) || Math.abs(a.length() - b.length()) > 1) {
            return false;
        }
        int i = 0;
        while (i < a.length() && i < b.length() && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        if (a.length() == b.length()) {
            return a.substring(i + 1).equals(b.substring(i + 1));
        }
        String longer = a.length() > b.length() ? a : b;
        String shorter = longer == a ? b : a;
        return longer.substring(i + 1).equals(shorter.substring(i));
    }
}
