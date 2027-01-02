package com.shimeta.rag.deep;

import com.shimeta.service.entity.EntityParser;
import com.shimeta.service.entity.EntityQuery;
import com.shimeta.service.entity.KnowledgeEntityService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 按代码核对证据，不靠提示词：对象对不上、型号对不上的丢掉；否定原样保留；
 * 同一对象同一属性说法不一、权威又相同的标冲突。一次请求用一个实例。
 */
public class EvidenceVerifier {

    public enum Polarity { YES, NO }

    /** value 是字段原值或整句原文，不截掉否定 */
    public record Fact(String entity, String field, String value, Polarity polarity, List<String> evidenceIds) {
    }

    public record Conflict(String entity, String field, List<String> values, List<String> evidenceIds) {
    }

    public record Review(List<Fact> facts, List<Conflict> conflicts, List<RetrievalLoop.Gap> missing) {
    }

    public record Dropped(String source, String reason) {
    }

    private static final Pattern NEGATION = Pattern.compile("不|否|无(?!需|须)|未|除外|暂停|停止");
    /** 问某个对象的位置、联系方式：问号词前面的就是对象 */
    private static final Pattern SUBJECT = Pattern.compile("^(?:请问)?(.{2,16}?)(?:都|也)?(?:在哪|在几[楼层]|的电话|电话是|的地址|地址是)");
    private static final Pattern PRONOUN = Pattern.compile("[你我他她它这那哪]");
    private static final Pattern MODEL = Pattern.compile("[a-z]+[-_]?\\d+[a-z0-9.-]*");

    private final List<EntityQuery.Candidate> named;
    private final String subject;
    private final Set<String> models = new LinkedHashSet<>();
    private final List<String> conditions;
    private final ToIntFunction<Evidence> authority;
    private final List<Dropped> dropped = new ArrayList<>();

    /**
     * @param named     问题里点到名称的条目
     * @param authority 证据来源的权威等级
     */
    public EvidenceVerifier(String question, List<EntityQuery.Candidate> named, List<String> conditions,
                            ToIntFunction<Evidence> authority) {
        this.named = named;
        this.conditions = conditions;
        this.authority = authority;
        String q = QueryAnalyzer.compact(question);
        Matcher s = SUBJECT.matcher(q);
        this.subject = named.isEmpty() && s.find() && !PRONOUN.matcher(s.group(1)).find() ? s.group(1) : null;
        Matcher m = MODEL.matcher(q);
        while (m.find()) {
            models.add(m.group());
        }
    }

    /** 这条证据能不能用 */
    public boolean accept(Evidence e) {
        String reason = reject(e);
        if (reason != null) {
            dropped.add(new Dropped(e.entityName() != null ? e.entityName() : e.source().locator(), reason));
        }
        return reason == null;
    }

    public List<Dropped> dropped() {
        return List.copyOf(dropped);
    }

    private String reject(Evidence e) {
        String text = QueryAnalyzer.compact((e.entityName() == null ? "" : e.entityName()) + e.text());
        if (!named.isEmpty() && e.entityName() != null
                && named.stream().noneMatch(c -> sameObject(e.entityName(), c))) {
            return "是别的对象的资料";
        }
        // 「甲和乙在几层」问的是两个对象，提到任意一个就留下
        if (subject != null && java.util.Arrays.stream(subject.split("和|与|、|以及")).noneMatch(text::contains)) {
            return "没有提到问的对象「" + subject + "」";
        }
        String wrong = otherModel(text);
        if (wrong != null) {
            return "型号或版本不是 " + wrong;
        }
        return null;
    }

    /**
     * 资料里提到了同一系列的型号，却没有一个是问到的，返回问的那个型号。
     * 问了几个型号时，提到其中任意一个的资料都留下；X100 和 X100S 是两个型号。
     */
    private String otherModel(String text) {
        if (models.isEmpty()) {
            return null;
        }
        List<String> found = new ArrayList<>();
        Matcher m = MODEL.matcher(text);
        while (m.find()) {
            found.add(m.group());
        }
        if (found.stream().anyMatch(models::contains)) {
            return null;
        }
        return models.stream().filter(model -> found.stream().anyMatch(f -> family(f).equals(family(model))))
                .findFirst().orElse(null);
    }

    private static String family(String model) {
        return model.replaceAll("\\d.*$", "");
    }

    private static boolean sameObject(String entityName, EntityQuery.Candidate c) {
        return EntityParser.nameKey(entityName).equals(EntityParser.nameKey(c.name()))
                || KnowledgeEntityService.mentioned(entityName, c);
    }

    /** 从证据里整理事实和冲突 */
    public Review review(List<QueryPlan.SubQuestion> subs, List<Evidence> evidence) {
        Set<String> terms = new LinkedHashSet<>();
        subs.forEach(s -> terms.addAll(s.mustAnswer()));
        Map<String, List<Claim>> claims = new LinkedHashMap<>();
        for (Evidence e : evidence) {
            String entity = e.entityName() == null ? "" : e.entityName();
            if (!e.fields().isEmpty()) {
                e.fields().forEach((k, v) -> claims.computeIfAbsent(entity + "\n" + k, x -> new ArrayList<>())
                        .add(new Claim(v, true, e)));
            }
            for (String term : terms) {
                if ("名称".equals(term) || e.fields().keySet().stream().anyMatch(k -> matches(k, term))) {
                    continue;
                }
                for (String sentence : e.text().split("[。；;\n]")) {
                    if (sentence.contains(term)) {
                        claims.computeIfAbsent(entity + "\n" + term, x -> new ArrayList<>())
                                .add(new Claim(sentence.strip(), false, e));
                    }
                }
            }
        }
        List<Fact> facts = new ArrayList<>();
        List<Conflict> conflicts = new ArrayList<>();
        claims.forEach((key, all) -> {
            String[] k = key.split("\n", 2);
            // 问了哪些属性就只整理哪些
            if (!terms.isEmpty() && terms.stream().noneMatch(t -> matches(k[1], t))) {
                return;
            }
            int top = all.stream().mapToInt(c -> authority.applyAsInt(c.evidence())).max().orElse(0);
            List<Claim> best = all.stream().filter(c -> authority.applyAsInt(c.evidence()) == top).toList();
            // 字段值不同就是不一致；整句说法不同很常见，只有一肯定一否定才算
            long distinct = best.stream()
                    .map(c -> c.field() ? QueryAnalyzer.compact(c.value()) : polarity(c.value()).name())
                    .distinct().count();
            List<String> ids = best.stream().map(c -> c.evidence().id()).distinct().toList();
            String entity = k[0].isEmpty() ? null : k[0];
            // 同一份文档里的几条记录字段不同，是几个同名对象（例如两层各一家），不是矛盾
            boolean namesakes = distinct > 1 && best.stream().allMatch(Claim::field)
                    && best.stream().map(c -> c.evidence().source().documentId()).distinct().count() == 1
                    && best.get(0).evidence().source().documentId() != null;
            if (namesakes) {
                best.stream().map(Claim::value).distinct().forEach(value -> facts.add(new Fact(entity, k[1], value,
                        polarity(value), best.stream().filter(c -> c.value().equals(value))
                        .map(c -> c.evidence().id()).distinct().toList())));
            } else if (distinct > 1 && entity != null) {
                conflicts.add(new Conflict(entity, k[1], best.stream().map(Claim::value).distinct().toList(), ids));
            } else {
                String value = best.get(0).value();
                facts.add(new Fact(entity, k[1], value, polarity(value), ids));
            }
        });
        List<RetrievalLoop.Gap> missing = QueryAnalyzer
                .uncovered(conditions, evidence.stream().map(Evidence::text).toList()).stream()
                .map(c -> new RetrievalLoop.Gap(null, c, "资料里没有这个条件")).toList();
        return new Review(facts, conflicts, missing);
    }

    private record Claim(String value, boolean field, Evidence evidence) {
    }

    private static boolean matches(String field, String term) {
        return field.contains(term) || term.contains(field);
    }

    private static Polarity polarity(String value) {
        return NEGATION.matcher(value).find() ? Polarity.NO : Polarity.YES;
    }
}
