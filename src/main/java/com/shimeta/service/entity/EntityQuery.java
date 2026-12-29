package com.shimeta.service.entity;

import com.shimeta.rag.pipeline.ChineseTokenizer;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 枚举、统计类问题（v2.3.0 第二批）：「商场有哪些火锅店？」「C区L3有几家餐厅？」。
 * 按问题里的条件词在结构化条目里筛选，平台直接整理出完整名单，不靠 Top K 检索碰运气。
 * <ul>
 *   <li>条件词：问题分词后去掉「商场、哪些、店」这类泛词；楼层写法统一（3楼 / 三层 → L3，负一楼 → B1，C区 → c区）；</li>
 *   <li>先只看名称、分类、品类、位置这些主要字段，都要命中；一条都没有再看全部字段；</li>
 *   <li>条件词在条目里找不到时，拆出条目里有的短词再试（「火锅店」→「火锅」）；</li>
 *   <li>一个条件词都没有（「有哪些店」）或一条都没筛出来，不按枚举处理，照常检索。</li>
 * </ul>
 */
public final class EntityQuery {

    private EntityQuery() {
    }

    public enum Intent { LIST, COUNT }

    /** 一个可供筛选的条目：名称、位置（显示用）、主要字段文字、全部字段文字（都已小写） */
    public record Candidate(String id, String knowledgeBaseId, String name, String location, String primaryText,
                            String fullText) {
    }

    /** 筛选结果：意图、用到的条件词、命中的条目（已去重排序）、是否只在全部字段里才命中 */
    public record Result(Intent intent, List<String> terms, List<Candidate> matches, boolean secondary) {
    }

    private static final Pattern LIST = Pattern.compile(
            "有哪些|有哪几|哪几家|哪些|都有什么|有什么(?:样的)?(?:店|餐厅|品牌|商户|商家|门店|吃的|好吃的)|列出|列举|推荐几家|推荐一些|有啥");
    private static final Pattern COUNT = Pattern.compile("多少家|几家|多少个|多少间|一共有|总共有|共有几|有多少");
    private static final Pattern FLOOR = Pattern.compile("(负)?([0-9]{1,2}|[一二三四五六七八九十])\\s*(?:楼|层|f|F)");
    private static final Pattern ZONE = Pattern.compile("([A-Da-d])\\s*区");
    private static final Pattern LB = Pattern.compile("(?<![A-Za-z])([LlBb])([0-9]{1,2})(?![0-9])");

    static final Set<String> GENERIC = Set.of("商场", "商城", "购物中心", "万象城", "这里", "这边", "你们", "我们", "附近", "里面",
            "里", "店", "店铺", "门店", "商户", "商家", "品牌", "家", "哪些", "哪几", "哪", "有", "有没有", "多少", "几", "一共",
            "总共", "共", "什么", "推荐", "一些", "可以", "列出", "列举", "请问", "吗", "呢", "都", "个", "间", "啥", "样",
            "的", "在", "楼", "层", "区", "我", "想", "要", "去", "吃", "好吃", "一下", "告诉", "帮", "查", "有名", "那些", "这些",
            "餐饮店", "店家", "铺", "铺位");

    public static Intent intent(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        if (COUNT.matcher(query).find()) {
            return Intent.COUNT;
        }
        return LIST.matcher(query).find() ? Intent.LIST : null;
    }

    /** 问题里的条件词（小写）：楼层、区域按统一写法，其他词去掉泛词 */
    public static List<String> terms(String query) {
        Set<String> out = new LinkedHashSet<>();
        String q = query == null ? "" : query;
        Matcher f = FLOOR.matcher(q);
        StringBuilder rest = new StringBuilder();
        int last = 0;
        while (f.find()) {
            String n = f.group(2);
            int num = n.chars().allMatch(Character::isDigit) ? Integer.parseInt(n) : "一二三四五六七八九十".indexOf(n) + 1;
            out.add((f.group(1) != null ? "b" : "l") + num);
            rest.append(q, last, f.start()).append(' ');
            last = f.end();
        }
        rest.append(q.substring(last));
        q = rest.toString();
        Matcher z = ZONE.matcher(q);
        while (z.find()) {
            out.add(z.group(1).toLowerCase(Locale.ROOT) + "区");
        }
        q = ZONE.matcher(q).replaceAll(" ");
        Matcher lb = LB.matcher(q);
        while (lb.find()) {
            out.add(lb.group(1).toLowerCase(Locale.ROOT) + lb.group(2));
        }
        q = LB.matcher(q).replaceAll(" ");
        q = LIST.matcher(q).replaceAll(" ");
        q = COUNT.matcher(q).replaceAll(" ");
        for (String t : ChineseTokenizer.tokenize(q)) {
            String w = t.toLowerCase(Locale.ROOT).strip();
            if (w.isEmpty() || GENERIC.contains(w) || w.length() == 1 && !Character.isLetterOrDigit(w.charAt(0))) {
                continue;
            }
            // 单个汉字（「涮」「的」）不作条件，太宽
            if (w.length() == 1 && Character.UnicodeScript.of(w.charAt(0)) == Character.UnicodeScript.HAN) {
                continue;
            }
            out.add(w);
        }
        return new ArrayList<>(out);
    }

    /**
     * 口语说法 → 资料里常用的分类词（条目里有这个分类词时才换）：「C区3楼有哪些餐厅」要列出全部餐饮，不只是名字带「餐厅」的。
     */
    static final java.util.Map<String, String> SYNONYMS = java.util.Map.ofEntries(
            java.util.Map.entry("餐厅", "餐饮"), java.util.Map.entry("饭店", "餐饮"), java.util.Map.entry("饭馆", "餐饮"),
            java.util.Map.entry("美食", "餐饮"), java.util.Map.entry("吃饭", "餐饮"), java.util.Map.entry("小吃", "餐饮"),
            java.util.Map.entry("餐馆", "餐饮"), java.util.Map.entry("衣服", "服饰"), java.util.Map.entry("服装", "服饰"),
            java.util.Map.entry("化妆品", "美妆"), java.util.Map.entry("手表", "钟表"), java.util.Map.entry("首饰", "珠宝"));

    /** 条件词在条目里找不到时，拆出条目里有的最长短词（「火锅店」→「火锅」）；都找不到返回 null */
    static String effectiveTerm(String term, String corpus) {
        String canonical = SYNONYMS.get(term);
        if (canonical != null && corpus.contains(canonical)) {
            return canonical;
        }
        if (corpus.contains(term)) {
            return term;
        }
        if (term.length() < 3) {
            return null;
        }
        for (int len = term.length() - 1; len >= 2; len--) {
            for (int i = 0; i + len <= term.length(); i++) {
                String sub = term.substring(i, i + len);
                if (!GENERIC.contains(sub) && corpus.contains(sub)) {
                    return sub;
                }
            }
        }
        return null;
    }

    public static Result match(String query, List<Candidate> candidates) {
        Intent intent = intent(query);
        if (intent == null || candidates == null || candidates.isEmpty()) {
            return null;
        }
        List<String> raw = terms(query);
        if (raw.isEmpty()) {
            return null;
        }
        StringBuilder primaryCorpus = new StringBuilder();
        StringBuilder fullCorpus = new StringBuilder();
        for (Candidate c : candidates) {
            primaryCorpus.append(c.primaryText()).append('\n');
            fullCorpus.append(c.fullText()).append('\n');
        }
        Result r = filter(intent, raw, candidates, primaryCorpus.toString(), false);
        if (r == null) {
            r = filter(intent, raw, candidates, fullCorpus.toString(), true);
        }
        return r;
    }

    private static Result filter(Intent intent, List<String> raw, List<Candidate> candidates, String corpus, boolean secondary) {
        List<String> terms = new ArrayList<>();
        for (String t : raw) {
            String e = effectiveTerm(t, corpus);
            if (e == null) {
                // 有一个条件在条目里根本没有（「海底捞」）：不按枚举答，交给检索和无资料提示
                return null;
            }
            terms.add(e);
        }
        Map<String, Candidate> byName = new LinkedHashMap<>();
        for (Candidate c : candidates) {
            String text = secondary ? c.fullText() : c.primaryText();
            if (terms.stream().allMatch(text::contains)) {
                byName.putIfAbsent(EntityParser.nameKey(c.name()), c);
            }
        }
        if (byName.isEmpty()) {
            return null;
        }
        List<Candidate> list = new ArrayList<>(byName.values());
        list.sort(Comparator.comparing((Candidate c) -> c.location() == null ? "~" : c.location()).thenComparing(Candidate::name));
        return new Result(intent, terms, list, secondary);
    }

    static final int MAX_LISTED = 40;

    /**
     * 放进提示词的名单：内容和回答要求分开写，回答要求里给一句示范说法，
     * 小模型照着说出来也是口语（不会念出「名称里明确带……」「资料里分类为……」这种话）。太多时只列前 40 个并写明总数。
     */
    public static String block(Result r) {
        int n = r.matches().size();
        List<String> subject = r.terms().stream().filter(t -> !isLocationTerm(t)).toList();
        // 名称里就带条件词的（「新京熹·北京涮肉火锅」）明确符合；只是分类写成「火锅/烤肉店」这种合并分类的，不一定符合
        List<Candidate> strong = new ArrayList<>();
        List<Candidate> broad = new ArrayList<>();
        for (Candidate c : r.matches()) {
            String name = c.name().toLowerCase(Locale.ROOT);
            boolean inName = !subject.isEmpty() && subject.stream().allMatch(name::contains);
            (inName ? strong : broad).add(c);
        }
        String merged = r.secondary() ? null : mergedCategory(r);
        String what = subject.isEmpty() ? "店" : String.join("", subject) + (String.join("", subject).endsWith("店") ? "" : "店");
        StringBuilder sb = new StringBuilder("【平台整理的名单】知识库里和「").append(String.join("、", r.terms()))
                .append("」有关的共 ").append(n).append(" 家。\n");
        if (merged != null && !strong.isEmpty() && !broad.isEmpty()) {
            String broadLabel = merged.endsWith("店") ? merged.substring(0, merged.length() - 1) : merged;
            sb.append(what).append("：");
            appendNames(sb, strong, MAX_LISTED);
            sb.append("\n其他").append(broadLabel).append("类的店：");
            appendNames(sb, broad, Math.max(0, MAX_LISTED - strong.size()));
            sb.append("\n回答要求：");
            if (r.intent() == Intent.COUNT) {
                sb.append("照这样说：「").append(what).append("有 ").append(strong.size()).append(" 家，算上其他")
                        .append(broadLabel).append("类的店一共 ").append(n).append(" 家。」需要时再列名称。");
            } else {
                sb.append("照这样说：「").append(what).append("有").append(sampleNames(strong)).append("。另外还有")
                        .append(broad.size()).append("家").append(broadLabel).append("类的店：……」，把两组的店名都说出来。");
            }
        } else {
            if (merged != null) {
                String label = merged.endsWith("店") ? merged.substring(0, merged.length() - 1) : merged;
                sb.append("（这些店在资料里都是").append(label).append("类）");
            }
            appendNames(sb, r.matches(), MAX_LISTED);
            sb.append("\n回答要求：");
            sb.append(r.intent() == Intent.COUNT
                    ? "先说一共 " + n + " 家，需要时再列名称。"
                    : "把这些店名逐个说出来（可以带位置），不要只挑一两个。");
            if (r.secondary()) {
                sb.append("这些店是在介绍里提到「").append(String.join("、", subject)).append("」，可以顺带说一句。");
            }
        }
        sb.append("不要加上面没有的店，不要说「名单」「资料」「分类」这些词。");
        return sb.toString();
    }

    private static String sampleNames(List<Candidate> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(2, list.size()); i++) {
            sb.append(i == 0 ? "" : "、").append(list.get(i).name());
        }
        if (list.size() > 2) {
            sb.append("等");
        }
        return sb.toString();
    }

    private static void appendNames(StringBuilder sb, List<Candidate> list, int max) {
        for (int i = 0; i < Math.min(list.size(), max); i++) {
            Candidate c = list.get(i);
            sb.append(i == 0 ? "" : "、").append(c.name());
            if (c.location() != null && !c.location().isBlank()) {
                sb.append("（").append(c.location()).append("）");
            }
        }
        if (list.size() > max) {
            sb.append(" 等");
        }
    }

    private static boolean isLocationTerm(String t) {
        return t.matches("[lb]\\d{1,2}|[a-d]区");
    }

    /**
     * 合并分类：命中的条目里，含条件词的分类字段写成「火锅/烤肉店」「咖啡/甜品」这种（有 / 或 、），返回出现最多的那个；没有返回 null
     */
    static String mergedCategory(Result r) {
        Map<String, Integer> count = new LinkedHashMap<>();
        for (Candidate c : r.matches()) {
            for (String seg : c.primaryText().split("\\s+")) {
                if ((seg.contains("/") || seg.contains("、")) && r.terms().stream().anyMatch(seg::contains)) {
                    count.merge(seg, 1, Integer::sum);
                }
            }
        }
        return count.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
    }

    // ==================== 答案核对（第四批） ====================

    /** 核对结果：名单外的已知名称、名单里漏掉的、资料里找不到的名称（列表格式的回答才判断） */
    public record Check(List<String> extra, List<String> missing, List<String> unknown) {
        public boolean clean() {
            return extra.isEmpty() && missing.isEmpty() && unknown.isEmpty();
        }
    }

    private static final Pattern LIST_LINE = Pattern.compile("^\\s*(?:[-*•·]|\\d{1,2}[.、)）]|[（(]\\d{1,2}[)）])\\s*(.+)$");
    private static final Pattern HEAD_CUT = Pattern.compile("[（(：:，,；;。\\s|]");

    /**
     * @param listed 这次给模型的名单（可以为空：不是枚举问题时只查「资料里找不到的名称」）
     * @param known  知识库里全部条目名称
     */
    public static Check check(String reply, List<String> listed, java.util.Collection<String> known) {
        List<String> extra = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        if (reply == null || reply.isBlank() || known == null || known.isEmpty()) {
            return new Check(extra, missing, unknown);
        }
        String r = EntityParser.nameKey(reply);
        Set<String> listedKeys = new LinkedHashSet<>();
        if (listed != null) {
            for (String n : listed) {
                listedKeys.add(EntityParser.nameKey(n));
            }
        }
        Set<String> knownKeys = new LinkedHashSet<>();
        for (String n : known) {
            String k = EntityParser.nameKey(n);
            if (k.length() >= 2) {
                knownKeys.add(k);
            }
        }
        if (!listedKeys.isEmpty()) {
            for (String n : known) {
                String k = EntityParser.nameKey(n);
                if (k.length() >= 2 && r.contains(k) && !listedKeys.contains(k)) {
                    extra.add(n);
                }
            }
            for (String n : listed) {
                if (!r.contains(EntityParser.nameKey(n))) {
                    missing.add(n);
                }
            }
        }
        // 列表格式的行：取每行开头的名称（括号、冒号前），在资料的条目名称里找不到就算「资料里没有」
        for (String line : reply.split("\\R")) {
            Matcher m = LIST_LINE.matcher(line);
            if (!m.find()) {
                continue;
            }
            String body = m.group(1).replace("**", "").strip();
            String[] parts = HEAD_CUT.split(body, 2);
            String head = parts.length == 0 ? "" : parts[0].strip();
            for (String item : head.split("[、/]")) {
                String k = EntityParser.nameKey(item);
                if (k.length() < 2 || k.length() > 24) {
                    continue;
                }
                boolean found = false;
                for (String kk : knownKeys) {
                    if (kk.contains(k) || k.contains(kk)) {
                        found = true;
                        break;
                    }
                }
                if (!found && looksLikeName(item)) {
                    unknown.add(item.strip());
                }
            }
        }
        return new Check(extra, missing, unknown);
    }

    /** 「C区L3层」「营业时间」这种不是名称 */
    private static boolean looksLikeName(String s) {
        String t = s.strip();
        return !t.matches(".*(区|层|楼|时间|地址|电话|位置|特色|营业|价格|优惠|说明|方式|注意|提示|步骤).*") && !t.matches("[A-Za-z]?[0-9\\-–:：~～ ]+");
    }
}
