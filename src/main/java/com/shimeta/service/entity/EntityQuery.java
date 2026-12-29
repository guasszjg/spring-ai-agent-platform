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
 * 枚举、统计类问题：「商场有哪些火锅店？」「C区L3有几家餐厅？」。
 * 按问题里的条件在结构化条目里筛选，得到一份「分层」结果，名单、计数、平台直答、模型提示和答案核对都用这同一份结果。
 * <ul>
 *   <li>条件：位置条件（L3、B1、C区）按位置字段精确匹配（L1 不命中 L10，B1 不命中 B1M）；其他条件词去掉泛词；</li>
 *   <li>证据分层：人工确认 / 名称里有 / 独立分类字段里有 → 可以确认；合并分类（「火锅/烤肉店」）、
 *       多家完全相同的模板描述、其他介绍字段 → 只是可能相关，不参加精确计数；人工排除 → 排除；</li>
 *   <li>同义词只换等价说法（餐厅 → 餐饮），不把子类扩成父类（「小吃」不再换成整个餐饮）；
 *       短词回退只去掉「店、馆、厅」这类后缀（火锅店 → 火锅），不把品牌拆开；</li>
 *   <li>同名不同铺位的分店分别保留，店铺数和品牌数分开算；</li>
 *   <li>不调用模型。</li>
 * </ul>
 */
public final class EntityQuery {

    private EntityQuery() {
    }

    /** LIST 列举；COUNT 数量；RECOMMEND 推荐（只能从确认的里面推荐，待确认的不列名称） */
    public enum Intent { LIST, COUNT, RECOMMEND }

    /** 证据等级：越小越可靠 */
    public enum Level {
        CONFIRMED_MANUAL("人工确认"), CONFIRMED_NAME("名称里有"), CONFIRMED_CATEGORY("分类里有"),
        POSSIBLE_MERGED("合并分类"), POSSIBLE_PARTIAL("名称或分类里部分提到"),
        POSSIBLE_TEMPLATE("多家相同的描述"), POSSIBLE_TEXT("介绍里提到");

        public final String label;

        Level(String label) {
            this.label = label;
        }

        public boolean confirmed() {
            return ordinal() <= CONFIRMED_CATEGORY.ordinal();
        }

        boolean primary() {
            return ordinal() <= POSSIBLE_PARTIAL.ordinal();
        }
    }

    /**
     * 一个可供筛选的条目。fields 为全部字段（原文），tags / excluded 为人工确认、排除的标签，
     * templateFields 为值在本库里被多家完全照抄的字段（字段名 → 出现次数）。
     */
    public record Candidate(String id, String knowledgeBaseId, String name, String location, String category,
                            Map<String, String> fields, Set<String> tags, Set<String> excluded,
                            Map<String, Integer> templateFields) {
        public Candidate {
            fields = fields == null ? Map.of() : fields;
            tags = tags == null ? Set.of() : tags;
            excluded = excluded == null ? Set.of() : excluded;
            templateFields = templateFields == null ? Map.of() : templateFields;
        }

        /** 去重键：名称 + 位置（同名不同铺位的分店分开） */
        public String key() {
            return EntityParser.nameKey(name) + "|" + (location == null ? "" : location.toLowerCase(Locale.ROOT).replaceAll("\\s", ""));
        }
    }

    /** 一条命中：条目、证据等级、依据（字段名和值） */
    public record Hit(Candidate candidate, Level level, String field, String value) {
        public String name() {
            return candidate.name();
        }
    }

    /**
     * 分层结果：可以确认的、可能相关的、被人工排除的；secondary 表示只在介绍字段里找到（名称、分类里都没有）。
     * page 为问题里要求的页码（默认 1）。
     */
    public record Result(Intent intent, List<String> terms, List<Hit> confirmed, List<Hit> possible, List<Hit> excluded,
                         boolean secondary, int page, String query) {
        /** 全部命中（确认的在前） */
        public List<Hit> all() {
            List<Hit> out = new ArrayList<>(confirmed);
            out.addAll(possible);
            return out;
        }

        public int brandCount() {
            Set<String> s = new LinkedHashSet<>();
            all().forEach(h -> s.add(EntityParser.nameKey(h.name())));
            return s.size();
        }

        public List<String> subject() {
            return terms.stream().filter(t -> !isLocationTerm(t)).toList();
        }

        /** 兼容旧调用：全部命中的条目 */
        public List<Candidate> matches() {
            return all().stream().map(Hit::candidate).toList();
        }
    }

    private static final Pattern LIST = Pattern.compile(
            "有哪些|有哪几|哪几家|哪些|都有什么|有什么(?:样的)?(?:店|餐厅|品牌|商户|商家|门店|吃的|好吃的)|列出|列举|推荐几家|推荐一些|有啥");
    private static final Pattern COUNT = Pattern.compile("多少家|几家|多少个|多少间|一共有|总共有|共有几|有多少");
    private static final Pattern PAGE = Pattern.compile("第\\s*([0-9]{1,3}|[一二三四五六七八九十])\\s*页");
    private static final Pattern RECOMMEND = Pattern.compile("推荐|适合|比较|哪家好|好吃|口碑|性价比|值得|特色");
    /** 要推荐（「推荐一家火锅店」「有哪些店可以推荐」「哪家好」）：只从确认的里面推荐 */
    /** 「一家」「两个」这类数量词，不当条件 */
    private static final Pattern QUANTITY = Pattern.compile("[一二两三四五几]\\s*(?:家|个|间)");
    private static final Pattern RECOMMEND_ASK = Pattern.compile("推荐|哪家好|哪个好|值得去");
    private static final Pattern FLOOR = Pattern.compile("(负)?([0-9]{1,2}|[一二三四五六七八九十])\\s*(?:楼|层|f|F)");
    private static final Pattern ZONE = Pattern.compile("([A-Da-d])\\s*区");
    private static final Pattern LB = Pattern.compile("(?<![A-Za-z])([LlBb])([0-9]{1,2})(?![0-9])");

    static final Set<String> GENERIC = Set.of("商场", "商城", "购物中心", "万象城", "这里", "这边", "你们", "我们", "附近", "里面",
            "里", "店", "店铺", "门店", "商户", "商家", "品牌", "家", "哪些", "哪几", "哪", "有", "有没有", "多少", "几", "一共",
            "总共", "共", "什么", "推荐", "一些", "可以", "列出", "列举", "请问", "吗", "呢", "都", "个", "间", "啥", "样",
            "的", "在", "楼", "层", "区", "我", "想", "要", "去", "吃", "好吃", "一下", "告诉", "帮", "查", "有名", "那些", "这些",
            "餐饮店", "店家", "铺", "铺位", "页", "第", "我想", "想吃", "想去", "想要", "想找", "可以推荐", "推荐一下");

    /** 分类类字段：值里有条件词且不是合并分类时，算「分类里有」 */
    static final List<String> CATEGORY_KEYS = List.of("分类", "类别", "类型", "所属分类", "经营品类", "品类", "业态");
    /** 位置类字段：只用来匹配位置条件，不参与条件词匹配 */
    static final List<String> LOCATION_KEYS = List.of("位置", "楼层", "区域", "铺位号");

    /**
     * 等价说法（只在条目里有右边的词时才换）。子类不换成父类：「小吃」「火锅」不会扩成整个「餐饮」。
     */
    static final Map<String, String> SYNONYMS = Map.ofEntries(
            Map.entry("餐厅", "餐饮"), Map.entry("饭店", "餐饮"), Map.entry("饭馆", "餐饮"), Map.entry("餐馆", "餐饮"),
            Map.entry("吃饭的地方", "餐饮"), Map.entry("衣服", "服饰"), Map.entry("服装", "服饰"),
            Map.entry("化妆品", "美妆"), Map.entry("手表", "钟表"), Map.entry("首饰", "珠宝"));

    /** 短词回退只去掉这些后缀 */
    private static final String SUFFIXES = "店馆厅铺屋吧坊城类";

    public static Intent intent(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        if (RECOMMEND_ASK.matcher(query).find()) {
            return Intent.RECOMMEND;
        }
        if (COUNT.matcher(query).find()) {
            return Intent.COUNT;
        }
        if (LIST.matcher(query).find() || PAGE.matcher(query).find()) {
            return Intent.LIST;
        }
        return null;
    }

    /** 问题里要的页码：「第2页」→ 2，没写为 1 */
    public static int page(String query) {
        Matcher m = query == null ? null : PAGE.matcher(query);
        if (m == null || !m.find()) {
            return 1;
        }
        String n = m.group(1);
        int p = n.chars().allMatch(Character::isDigit) ? Integer.parseInt(n) : "一二三四五六七八九十".indexOf(n) + 1;
        return Math.max(1, p);
    }

    /** 问题像推荐、比较（适合交给模型整理），不像精确名单 */
    public static boolean looksLikeRecommendation(String query) {
        return query != null && RECOMMEND.matcher(query).find();
    }

    /** 问题里的条件词（小写）：楼层、区域按统一写法，其他词去掉泛词 */
    public static List<String> terms(String query) {
        Set<String> out = new LinkedHashSet<>();
        String q = query == null ? "" : PAGE.matcher(query).replaceAll(" ");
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
        q = RECOMMEND_ASK.matcher(q).replaceAll(" ");
        q = QUANTITY.matcher(q).replaceAll(" ");
        String lowerQ = q.toLowerCase(Locale.ROOT);
        for (String t : mergeSingles(ChineseTokenizer.tokenize(q), lowerQ)) {
            String w = t.toLowerCase(Locale.ROOT).strip();
            if (w.isEmpty() || GENERIC.contains(w) || w.length() == 1 && !Character.isLetterOrDigit(w.charAt(0))) {
                continue;
            }
            if (w.length() == 1 && Character.UnicodeScript.of(w.charAt(0)) == Character.UnicodeScript.HAN) {
                continue;
            }
            out.add(w);
        }
        return new ArrayList<>(out);
    }

    /**
     * 分词把「烧肉店」切成「烧 / 肉店」时，单个汉字和后面的词在原句里连着就拼回去（「烧肉店」），
     * 否则「肉店」会去命中「烤肉店」。拼不起来的单字照旧丢掉。
     */
    static List<String> mergeSingles(List<String> tokens, String lowerQuery) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            String t = tokens.get(i);
            if (t.length() == 1 && Character.UnicodeScript.of(t.charAt(0)) == Character.UnicodeScript.HAN
                    && !GENERIC.contains(t) && i + 1 < tokens.size()) {
                String joined = (t + tokens.get(i + 1)).toLowerCase(Locale.ROOT);
                if (lowerQuery.contains(joined) && !GENERIC.contains(tokens.get(i + 1))) {
                    out.add(joined);
                    i++;
                    continue;
                }
            }
            out.add(t);
        }
        return out;
    }

    static boolean isLocationTerm(String t) {
        return t.matches("[lb]\\d{1,2}|[a-d]区");
    }

    /** 位置条件精确匹配：前后不能紧挨字母数字（L1 不命中 L10，B1 不命中 B1M、CB1） */
    static boolean locationMatches(String location, String term) {
        if (location == null || location.isBlank()) {
            return false;
        }
        String loc = location.toLowerCase(Locale.ROOT);
        if (term.endsWith("区")) {
            return Pattern.compile("(?<![a-z0-9])" + Pattern.quote(term)).matcher(loc).find();
        }
        return Pattern.compile("(?<![a-z0-9])" + Pattern.quote(term) + "(?![a-z0-9])").matcher(loc).find();
    }

    /** 条件词在条目里的写法（展示用）：候选写法里的第一个；都找不到返回 null */
    static String effectiveTerm(String term, String corpus) {
        List<String> v = variants(term, corpus);
        return v.isEmpty() ? null : v.get(0);
    }

    /**
     * 同一个条件的几种写法（按优先顺序，只留条目里出现过的）：等价说法、原词、去掉「店、馆、厅」等后缀的短词。
     * 匹配时任一写法命中即可（OR），每个条目各自判断，不会因为库里有人用了完整词（「丁火锅店」）
     * 就只按完整词找、漏掉只写了「火锅」的条目。短词至少 2 个字、不是泛词，不拆品牌名。
     */
    static List<String> variants(String term, String corpus) {
        Set<String> out = new LinkedHashSet<>(forms(term, corpus));
        // 分词把动词连上了（「吃火锅」「买衣服」）：去掉开头的一个常用动词再试
        if (out.isEmpty() && term.length() >= 3 && VERB_PREFIX.indexOf(term.charAt(0)) >= 0) {
            out.addAll(forms(term.substring(1), corpus));
        }
        return new ArrayList<>(out);
    }

    /** 开头可以去掉的常用动词（不含任何行业词） */
    private static final String VERB_PREFIX = "吃喝买逛找去看玩";

    private static List<String> forms(String term, String corpus) {
        Set<String> out = new LinkedHashSet<>();
        String canonical = SYNONYMS.get(term);
        if (canonical != null && corpus.contains(canonical)) {
            out.add(canonical);
        }
        if (corpus.contains(term)) {
            out.add(term);
        }
        String t = term;
        while (t.length() >= 3 && SUFFIXES.indexOf(t.charAt(t.length() - 1)) >= 0) {
            t = t.substring(0, t.length() - 1);
            if (GENERIC.contains(t)) {
                continue;
            }
            String syn = SYNONYMS.get(t);
            if (syn != null && corpus.contains(syn)) {
                out.add(syn); // 「服装店」→「服装」→ 等价的「服饰」
            }
            if (corpus.contains(t)) {
                out.add(t);
            }
        }
        return new ArrayList<>(out);
    }

    private static final Pattern SEPARATORS = Pattern.compile("[/、，,|&＆+＋;；]");
    private static final Pattern NAME_SPLIT = Pattern.compile("[·・•\\-—_\\s|/、，,&＆+＋]+");
    private static final Pattern BRACKETS = Pattern.compile("[（(【\\[][^）)】\\]]*[）)】\\]]");

    static boolean merged(String value) {
        return SEPARATORS.matcher(value).find();
    }

    /**
     * 中心词在后：一段文字（去掉括号里的分店说明、按分隔符拆段后）有一段以条件词结尾，
     * 允许后面再跟「店、馆、厅」这类后缀，才算这段说的就是这类东西。
     * 「北京涮肉火锅」「丁火锅店」「咖啡厅」是；「火锅底料零售」「火锅设备销售」只是提到，不是。
     */
    static boolean headMatches(String text, String term) {
        if (text == null || term == null || term.isEmpty()) {
            return false;
        }
        String s = BRACKETS.matcher(text.toLowerCase(Locale.ROOT)).replaceAll(" ");
        for (String seg : NAME_SPLIT.split(s)) {
            String x = seg.strip();
            while (!x.isEmpty()) {
                if (x.endsWith(term)) {
                    return true;
                }
                if (x.length() > term.length() && SUFFIXES.indexOf(x.charAt(x.length() - 1)) >= 0) {
                    x = x.substring(0, x.length() - 1);
                } else {
                    break;
                }
            }
        }
        return false;
    }

    /** 一个条件（几种写法任一）在一个条目上的最好证据；人工排除优先于一切，其次人工确认；没有返回 null */
    static Hit evidence(Candidate c, List<String> forms) {
        for (String term : forms) {
            for (String tag : c.excluded()) {
                if (tag.toLowerCase(Locale.ROOT).contains(term)) {
                    return new Hit(c, null, "人工排除", tag);
                }
            }
        }
        for (String term : forms) {
            for (String tag : c.tags()) {
                if (tag.toLowerCase(Locale.ROOT).contains(term)) {
                    return new Hit(c, Level.CONFIRMED_MANUAL, "人工确认", tag);
                }
            }
        }
        Hit best = null;
        for (String term : forms) {
            Hit h = autoEvidence(c, term);
            if (h != null && (best == null || h.level().ordinal() < best.level().ordinal())) {
                best = h;
            }
        }
        return best;
    }

    /** 单个写法的证据（含人工结果） */
    static Hit evidence(Candidate c, String term) {
        return evidence(c, List.of(term));
    }

    /**
     * 自动判断的证据。只包含条件词（子串）的不能确认：
     * 名称、独立分类以条件词为中心词 → 确认；合并分类里有一项以它为中心词 → 待确认（合并分类）；
     * 名称、分类只是提到（「火锅底料零售」）→ 待确认（部分提到）；介绍、多家相同的描述里提到 → 弱证据。
     */
    private static Hit autoEvidence(Candidate c, String term) {
        String name = c.name() == null ? "" : c.name();
        Hit best = null;
        if (name.toLowerCase(Locale.ROOT).contains(term)) {
            if (headMatches(name, term)) {
                return new Hit(c, Level.CONFIRMED_NAME, "名称", name);
            }
            best = new Hit(c, Level.POSSIBLE_PARTIAL, "名称", name);
        }
        for (Map.Entry<String, String> e : c.fields().entrySet()) {
            String key = e.getKey().strip();
            String value = e.getValue();
            if (value == null || LOCATION_KEYS.contains(key) || !value.toLowerCase(Locale.ROOT).contains(term)) {
                continue;
            }
            Level level;
            if (CATEGORY_KEYS.contains(key)) {
                if (merged(value)) {
                    boolean part = false;
                    for (String p : SEPARATORS.split(value)) {
                        part |= headMatches(p, term);
                    }
                    level = part ? Level.POSSIBLE_MERGED : Level.POSSIBLE_PARTIAL;
                } else {
                    level = headMatches(value, term) ? Level.CONFIRMED_CATEGORY : Level.POSSIBLE_PARTIAL;
                }
            } else {
                level = c.templateFields().containsKey(key) ? Level.POSSIBLE_TEMPLATE : Level.POSSIBLE_TEXT;
            }
            if (best == null || level.ordinal() < best.level().ordinal()) {
                best = new Hit(c, level, key, value);
            }
        }
        return best;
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
        StringBuilder corpus = new StringBuilder();
        for (Candidate c : candidates) {
            corpus.append(c.name()).append(' ');
            c.fields().forEach((k, v) -> corpus.append(v).append(' '));
            c.tags().forEach(t -> corpus.append(t).append(' '));
            corpus.append('\n');
        }
        String all = corpus.toString().toLowerCase(Locale.ROOT);
        List<String> terms = new ArrayList<>();
        // 每个条件一组写法：组内任一命中（OR），不同条件都要满足（AND）
        List<List<String>> subject = new ArrayList<>();
        for (String t : raw) {
            if (isLocationTerm(t)) {
                terms.add(t);
                continue;
            }
            List<String> forms = variants(t, all);
            if (forms.isEmpty()) {
                // 有一个条件在条目里根本没有（「海底捞」）：不按枚举答，交给检索和无资料提示
                return null;
            }
            terms.add(forms.get(0));
            subject.add(forms);
        }
        List<String> places = terms.stream().filter(EntityQuery::isLocationTerm).toList();
        Map<String, Hit> best = new LinkedHashMap<>();
        Map<String, Hit> excluded = new LinkedHashMap<>();
        for (Candidate c : candidates) {
            if (!places.stream().allMatch(p -> locationMatches(c.location(), p))) {
                continue;
            }
            Hit worst = null;
            Hit exclude = null;
            boolean ok = true;
            for (List<String> t : subject) {
                Hit h = evidence(c, t);
                if (h == null) {
                    ok = false;
                    break;
                }
                if (h.level() == null) {
                    exclude = h;
                    break;
                }
                if (worst == null || h.level().ordinal() > worst.level().ordinal()) {
                    worst = h;
                }
            }
            if (exclude != null) {
                excluded.putIfAbsent(c.key(), exclude);
                continue;
            }
            if (!ok) {
                continue;
            }
            if (worst == null) {
                // 只有位置条件（「C区3楼有哪些店」）：位置精确匹配即可确认
                worst = new Hit(c, Level.CONFIRMED_CATEGORY, "位置", c.location());
            }
            Hit prev = best.get(c.key());
            if (prev == null || worst.level().ordinal() < prev.level().ordinal()) {
                best.put(c.key(), worst);
            }
        }
        if (best.isEmpty()) {
            return excluded.isEmpty() ? null : new Result(intent, terms, List.of(), List.of(), new ArrayList<>(excluded.values()),
                    false, page(query), query);
        }
        boolean anyPrimary = best.values().stream().anyMatch(h -> h.level().primary());
        List<Hit> confirmed = new ArrayList<>();
        List<Hit> possible = new ArrayList<>();
        for (Hit h : best.values()) {
            if (anyPrimary && !h.level().primary()) {
                // 名称、分类里已经有符合的，只在介绍里顺带提到的（「主营：潮汕菜、咖啡甜点」）不算
                continue;
            }
            (h.level().confirmed() ? confirmed : possible).add(h);
        }
        Comparator<Hit> order = Comparator.comparing((Hit h) -> h.candidate().location() == null ? "~" : h.candidate().location())
                .thenComparing(Hit::name);
        confirmed.sort(order);
        possible.sort(order);
        return new Result(intent, terms, confirmed, possible, new ArrayList<>(excluded.values()), !anyPrimary, page(query), query);
    }

    // ==================== 说法 ====================

    static String what(Result r) {
        String s = String.join("", r.subject());
        if (s.isEmpty()) {
            return "店";
        }
        return SUFFIXES.indexOf(s.charAt(s.length() - 1)) >= 0 ? s : s + "店";
    }

    /** 位置范围（「C区L3」）；只有位置、没有品类时后面加「的」，读成「L1的店」 */
    static String scope(Result r) {
        StringBuilder sb = new StringBuilder();
        r.terms().stream().filter(t -> t.endsWith("区")).forEach(t -> sb.append(t.toUpperCase(Locale.ROOT)));
        r.terms().stream().filter(t -> isLocationTerm(t) && !t.endsWith("区")).forEach(t -> sb.append(t.toUpperCase(Locale.ROOT)));
        if (sb.length() > 0 && r.subject().isEmpty()) {
            sb.append("的");
        }
        return sb.toString();
    }

    /** 可能相关的那组为什么不能确认（取最常见的原因） */
    static String possibleReason(Result r) {
        Map<String, Integer> reasons = new LinkedHashMap<>();
        for (Hit h : r.possible()) {
            String reason = switch (h.level()) {
                case POSSIBLE_MERGED -> "资料里只写了「" + h.value() + "」，没有细分";
                case POSSIBLE_PARTIAL -> h.field() + "里只是提到这个词";
                case POSSIBLE_TEMPLATE -> "只是介绍里有，而且这几家的" + h.field() + "是同一段话";
                default -> "只是介绍里提到";
            };
            reasons.merge(reason, 1, Integer::sum);
        }
        return reasons.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("资料里没有细分");
    }

    static String nameWithPlace(Hit h) {
        String loc = h.candidate().location();
        return loc == null || loc.isBlank() ? h.name() : h.name() + "（" + loc + "）";
    }

    /**
     * 名称串，整条加（不截断半个店名），加上这条后全文超过 cap 字就停；返回实际放进去的条目。
     * cap 是全文长度上限，没有「负数表示不限」的约定：cap 不够时一条也不放。
     */
    static List<Hit> fit(List<Hit> list, int cap, StringBuilder sb) {
        List<Hit> shown = new ArrayList<>();
        for (Hit h : list) {
            String item = (shown.isEmpty() ? "" : "、") + nameWithPlace(h);
            if ((long) sb.length() + item.length() > cap) {
                break;
            }
            sb.append(item);
            shown.add(h);
        }
        return shown;
    }

    /**
     * 放进提示词的名单：文字和实际放进去的名称（答案核对只按这些判断漏答）；
     * maxChars 为分到的字数，style 为「完整」或「精简」，trimmed 为裁剪说明（没裁剪为空）。
     */
    public record Block(String text, List<String> shownNames, int maxChars, String style, String trimmed) {
        public Block(String text, List<String> shownNames) {
            this(text, shownNames, -1, "完整", null);
        }
    }

    static final int MAX_LISTED = 40;
    /** 不限字数（兼容旧调用、管理端预览） */
    public static final int UNLIMITED = Integer.MAX_VALUE / 2;
    /** 字数和 token 的换算：和资料切片裁剪（ContextBudgetPruner）一样按一个字约 1.3 个 token 估 */
    public static final double TOKENS_PER_CHAR = 1.3;

    public static int tokensForChars(int chars) {
        return chars <= 0 ? 0 : (int) Math.ceil(chars * TOKENS_PER_CHAR);
    }

    public static int charsForTokens(int tokens) {
        return tokens <= 0 ? 0 : (int) Math.floor(tokens / TOKENS_PER_CHAR);
    }

    /**
     * 给模型的名单，保证 {@code text().length() <= maxChars}（maxChars 为 {@link #UNLIMITED} 时不限）。
     * 放不下时依次：整条少放名称（写明「等」）→ 换成精简的回答要求（去掉示范说法和说明）→ 再少放名称；
     * 列举问题一个名称都放不下、或连数量都放不下时返回 null（不放名单，资料照常给模型）。
     * 数量问题只放确认的名称（最多 10 个）和可能相关的家数，不放整份名单。
     */
    public static Block block(Result r, int maxChars) {
        if (r == null || r.all().isEmpty() || maxChars <= 0) {
            return null;
        }
        Block full = fitStyle(r, maxChars, false);
        // 完整要求放得下全部名称就用完整的；否则看精简要求能不能多放几个名称
        if (full != null && full.trimmed() == null) {
            return full;
        }
        Block compact = fitStyle(r, maxChars, true);
        if (full == null) {
            return compact;
        }
        return compact != null && compact.shownNames().size() > full.shownNames().size() ? compact : full;
    }

    /** 一种回答要求下，名称逐步少放，直到全文不超过 maxChars；列举问题一个名称都放不下时返回 null */
    private static Block fitStyle(Result r, int maxChars, boolean compact) {
        int cap = maxChars;
        for (int i = 0; i < 12 && cap > 0; i++) {
            Block b = render(r, cap, compact, maxChars);
            int over = b.text().length() - maxChars;
            if (over <= 0) {
                boolean needNames = r.intent() == Intent.LIST
                        || r.intent() == Intent.RECOMMEND && !r.confirmed().isEmpty();
                return needNames && b.shownNames().isEmpty() ? null : b;
            }
            cap -= over;
        }
        return null;
    }

    private static Block render(Result r, int budget, boolean compact, int maxChars) {
        if (r.intent() == Intent.RECOMMEND) {
            return renderRecommend(r, budget, compact, maxChars);
        }
        String what = what(r);
        String scope = scope(r);
        int nc = r.confirmed().size();
        int np = r.possible().size();
        List<String> shown = new ArrayList<>();
        int listedTotal;
        StringBuilder sb = new StringBuilder("【平台整理的名单】");
        if (np == 0) {
            sb.append(scope).append(what).append("共 ").append(nc).append(" 家");
            if (!compact && r.brandCount() < nc) {
                sb.append("（").append(r.brandCount()).append(" 个品牌）");
            }
            sb.append("：");
            List<Hit> list = r.intent() == Intent.COUNT ? r.confirmed().subList(0, Math.min(10, nc)) : r.confirmed();
            listedTotal = r.intent() == Intent.COUNT ? 0 : nc;
            List<Hit> s = fit(list.subList(0, Math.min(MAX_LISTED, list.size())), budget, sb);
            s.forEach(h -> shown.add(h.name()));
            if (s.size() < nc) {
                sb.append(" 等");
            }
            if (compact) {
                sb.append("\n要求：").append(r.intent() == Intent.COUNT ? "先说一共 " + nc + " 家。" : "逐个说出店名。");
            } else {
                sb.append("\n回答要求：");
                sb.append(r.intent() == Intent.COUNT ? "先说一共 " + nc + " 家，需要时再说几个名称。"
                        : "把这些店名逐个说出来（可以带位置），不要只挑一两个" + (s.size() < nc ? "，最后说还有其他几家" : "") + "。");
            }
        } else if (nc > 0) {
            sb.append("可以确认的").append(scope).append(what).append(" ").append(nc).append(" 家：");
            List<Hit> s = fit(r.confirmed(), budget, sb);
            s.forEach(h -> shown.add(h.name()));
            listedTotal = nc + (r.intent() == Intent.LIST ? np : 0);
            if (s.size() < nc) {
                sb.append(" 等");
            }
            sb.append("\n还不能确认的 ").append(np).append(" 家");
            if (!compact) {
                sb.append("（").append(possibleReason(r)).append("）");
            }
            if (r.intent() == Intent.LIST) {
                sb.append("：");
                List<Hit> sp = fit(r.possible().subList(0, Math.min(MAX_LISTED, np)), budget, sb);
                sp.forEach(h -> shown.add(h.name()));
                if (sp.size() < np) {
                    sb.append(" 等");
                }
            }
            if (compact) {
                sb.append("\n要求：分开说能确认的和不能确认的，不要说成一共 ").append(nc + np).append(" 家。");
            } else {
                sb.append("\n回答要求：照这样说：「可以确认的").append(what).append("有").append(sampleNames(s)).append("。");
                if (r.intent() == Intent.COUNT) {
                    sb.append("另外还有 ").append(np).append(" 家没有细分，暂时无法确认").append(what).append("一共有几家。」");
                } else {
                    sb.append("另外还有 ").append(np).append(" 家没有细分，不确定是不是").append(what).append("：……」");
                }
                sb.append("不要说成一共有 ").append(nc + np).append(" 家").append(what).append("，也不要说只有 ").append(nc).append(" 家。");
            }
        } else {
            sb.append("没有能确认是").append(scope).append(what).append("的店。可能相关的 ").append(np).append(" 家");
            if (!compact) {
                sb.append("（").append(possibleReason(r)).append("）");
            }
            listedTotal = r.intent() == Intent.LIST ? np : 0;
            if (r.intent() == Intent.LIST) {
                sb.append("：");
                List<Hit> sp = fit(r.possible().subList(0, Math.min(MAX_LISTED, np)), budget, sb);
                sp.forEach(h -> shown.add(h.name()));
                if (sp.size() < np) {
                    sb.append(" 等");
                }
            }
            if (compact) {
                sb.append("\n要求：说暂时没法确认，不要说成确定是").append(what).append("。");
            } else {
                sb.append("\n回答要求：照这样说：「暂时没法确认有哪些").append(what).append("，可能相关的有……，具体可以问服务台。」不要说成确定是").append(what).append("。");
            }
        }
        sb.append(compact ? "不要加别的店。" : "不要加上面没有的店，不要说「名单」「资料」「分类」这些词。");
        List<String> reasons = new ArrayList<>();
        if (compact) {
            reasons.add("预算不够，回答要求改成精简版");
        }
        if (shown.size() < listedTotal) {
            reasons.add("名单放不下，列了 " + shown.size() + " / " + listedTotal + " 家");
        }
        return new Block(sb.toString(), shown, maxChars >= UNLIMITED ? -1 : maxChars, compact ? "精简" : "完整",
                reasons.isEmpty() ? null : String.join("；", reasons));
    }

    /** 推荐：只列可以确认的名称；待确认的只给数量，不让模型推荐 */
    private static Block renderRecommend(Result r, int budget, boolean compact, int maxChars) {
        String what = what(r);
        String scope = scope(r);
        int nc = r.confirmed().size();
        int np = r.possible().size();
        List<String> shown = new ArrayList<>();
        StringBuilder sb = new StringBuilder("【平台整理的名单】");
        if (nc > 0) {
            sb.append("可以确认的").append(scope).append(what).append(" ").append(nc).append(" 家：");
            List<Hit> s = fit(r.confirmed().subList(0, Math.min(MAX_LISTED, nc)), budget, sb);
            s.forEach(h -> shown.add(h.name()));
            if (s.size() < nc) {
                sb.append(" 等");
            }
        } else {
            sb.append("没有能确认是").append(scope).append(what).append("的店");
        }
        if (np > 0) {
            sb.append("\n另有 ").append(np).append(" 家没法确认是不是").append(what);
        }
        if (compact) {
            sb.append(nc > 0 ? "\n要求：只从可以确认的里面推荐。" : "\n要求：说暂时没法确认，不要推荐。");
        } else {
            sb.append(nc > 0
                    ? "\n回答要求：只从可以确认的里面推荐一两家（可以带位置），没法确认的不要推荐，也不要编口味、价格、评价。"
                    : "\n回答要求：说暂时没法确认有哪些" + what + "，具体可以问服务台；不要推荐，不要编店名。");
            sb.append("不要说「名单」「资料」「分类」这些词。");
        }
        String trimmed = shown.size() < nc ? "名单放不下，列了 " + shown.size() + " / " + nc + " 家" : null;
        if (compact) {
            trimmed = trimmed == null ? "预算不够，回答要求改成精简版" : "预算不够，回答要求改成精简版；" + trimmed;
        }
        return new Block(sb.toString(), shown, maxChars >= UNLIMITED ? -1 : maxChars, compact ? "精简" : "完整", trimmed);
    }

    /** 兼容旧调用：不限字数 */
    public static String block(Result r) {
        Block b = block(r, UNLIMITED);
        return b == null ? null : b.text();
    }

    private static String sampleNames(List<Hit> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(2, list.size()); i++) {
            sb.append(i == 0 ? "" : "、").append(list.get(i).name());
        }
        if (list.size() > 2) {
            sb.append("等");
        }
        return sb.toString();
    }

    // ==================== 平台直接回答 ====================

    public static final int PAGE_SIZE = 10;

    /** 平台直答：文字和这一页列出的名称 */
    public record Direct(String text, List<String> shownNames, int page, int pages) {
    }

    /** 平台直接回答（不调用模型）。短句、适合屏幕和语音；名单分页，每页 10 家 */
    public static Direct direct(Result r) {
        String what = what(r);
        String scope = scope(r);
        int nc = r.confirmed().size();
        int np = r.possible().size();
        List<String> shown = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        if (r.intent() == Intent.RECOMMEND) {
            if (nc == 0) {
                sb.append("暂时没法确认有哪些").append(scope).append(what).append("，具体可以问服务台。");
            } else {
                sb.append("可以确认的").append(scope).append(what).append("有：");
                appendPlace(sb, r.confirmed().subList(0, Math.min(PAGE_SIZE, nc)), shown);
                sb.append("。");
                if (np > 0) {
                    sb.append("另外还有 ").append(np).append(" 家没法确认是不是").append(what).append("。");
                }
            }
            return new Direct(sb.toString(), shown, 1, 1);
        }
        if (r.intent() == Intent.COUNT) {
            if (np == 0) {
                sb.append(scope).append(what).append("一共有 ").append(nc).append(" 家");
                if (r.brandCount() < nc) {
                    sb.append("（").append(r.brandCount()).append(" 个品牌，同一品牌的不同店铺分开算）");
                }
                sb.append("。");
                if (nc <= 5) {
                    sb.append("分别是");
                    appendPlain(sb, r.confirmed(), shown);
                    sb.append("。");
                }
            } else if (nc > 0) {
                sb.append("可以确认的").append(scope).append(what).append("有 ").append(nc).append(" 家：");
                appendPlain(sb, r.confirmed().subList(0, Math.min(PAGE_SIZE, nc)), shown);
                sb.append("。另外还有 ").append(np).append(" 家").append(possibleReason(r)).append("，暂时无法确认")
                        .append(what).append("一共有几家。");
            } else {
                sb.append("暂时没法确认").append(scope).append("有几家").append(what).append("：")
                        .append(np).append(" 家可能相关，但").append(possibleReason(r)).append("。具体可以问服务台。");
            }
            return new Direct(sb.toString(), shown, 1, 1);
        }
        List<Hit> all = r.all();
        int pages = Math.max(1, (all.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.min(r.page(), pages);
        List<Hit> slice = all.subList((page - 1) * PAGE_SIZE, Math.min(all.size(), page * PAGE_SIZE));
        List<Hit> sc = slice.stream().filter(h -> h.level().confirmed()).toList();
        List<Hit> sp = slice.stream().filter(h -> !h.level().confirmed()).toList();
        if (np == 0) {
            sb.append(scope).append(what).append("共有 ").append(nc).append(" 家");
            if (pages > 1) {
                sb.append("，这是第 ").append(page).append(" 页");
            }
            sb.append("：");
            appendPlace(sb, sc, shown);
            sb.append("。");
        } else {
            if (!sc.isEmpty()) {
                sb.append(page == 1 ? "可以确认的" : "接着上一页，可以确认的").append(scope).append(what).append("有：");
                appendPlace(sb, sc, shown);
                sb.append("。");
            } else if (nc == 0) {
                sb.append("暂时没法确认有哪些").append(scope).append(what).append("。");
            }
            if (!sp.isEmpty()) {
                sb.append(nc == 0 ? "可能相关的有" : "另外还有 " + np + " 家" + possibleReason(r) + "，不确定是不是" + what)
                        .append("：");
                appendPlace(sb, sp, shown);
                sb.append("。");
            }
        }
        if (pages > 1 && page < pages) {
            sb.append("一共 ").append(pages).append(" 页，要看后面的，可以在问题后面加上「第").append(page + 1).append("页」。");
        }
        return new Direct(sb.toString(), shown, page, pages);
    }

    private static void appendPlain(StringBuilder sb, List<Hit> list, List<String> shown) {
        for (int i = 0; i < list.size(); i++) {
            sb.append(i == 0 ? "" : "、").append(list.get(i).name());
            shown.add(list.get(i).name());
        }
    }

    private static void appendPlace(StringBuilder sb, List<Hit> list, List<String> shown) {
        for (int i = 0; i < list.size(); i++) {
            sb.append(i == 0 ? "" : "、").append(nameWithPlace(list.get(i)));
            shown.add(list.get(i).name());
        }
    }

    // ==================== 答案核对 ====================

    /** 核对结果：名单外的已知名称、名单里漏掉的、资料里找不到的名称（列表格式的回答才判断） */
    public record Check(List<String> extra, List<String> missing, List<String> unknown) {
        public boolean clean() {
            return extra.isEmpty() && missing.isEmpty() && unknown.isEmpty();
        }
    }

    private static final Pattern LIST_LINE = Pattern.compile("^\\s*(?:[-*•·]|\\d{1,2}[.、)）]|[（(]\\d{1,2}[)）])\\s*(.+)$");
    private static final Pattern HEAD_CUT = Pattern.compile("[（(：:，,；;。\\s|]");

    /**
     * @param listed 这次实际给模型看到的名称（没展示的不算漏答；可以为空：不是枚举问题时只查「资料里找不到的名称」）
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
            Set<String> seen = new LinkedHashSet<>();
            for (String n : known) {
                String k = EntityParser.nameKey(n);
                if (k.length() >= 2 && r.contains(k) && !listedKeys.contains(k) && seen.add(k)
                        && listedKeys.stream().noneMatch(l -> l.contains(k))) {
                    extra.add(n);
                }
            }
            Set<String> seenMissing = new LinkedHashSet<>();
            for (String n : listed) {
                if (!r.contains(EntityParser.nameKey(n)) && seenMissing.add(n)) {
                    missing.add(n);
                }
            }
        }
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

    private static boolean looksLikeName(String s) {
        String t = s.strip();
        return !t.matches(".*(区|层|楼|时间|地址|电话|位置|特色|营业|价格|优惠|说明|方式|注意|提示|步骤).*") && !t.matches("[A-Za-z]?[0-9\\-–:：~～ ]+");
    }
}
