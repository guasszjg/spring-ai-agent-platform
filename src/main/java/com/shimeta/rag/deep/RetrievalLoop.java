package com.shimeta.rag.deep;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 补查循环：按子问题查，缺什么再查什么；查不到新东西、查询重复或预算用完就停。
 * 不调模型、不调工具和工作流。一次请求用一个实例。
 */
public class RetrievalLoop {

    /** 逐个对象补查时最多几个，超出按部分处理 */
    static final int MAX_ENTITIES = 10;

    /** 一轮查询，写进调用链路 */
    public record Round(String subId, String query, int hits, int added, long elapsedMs,
                        int retrievalsLeft, int pagesLeft, int requestsLeft, StopReason stop,
                        List<Evidence> fresh) {
    }

    public record Gap(String entity, String field, String reason) {
    }

    /** @param listComplete 只有枚举读完了全部分页且总数确定才为 true */
    public record Outcome(List<Evidence> evidence, List<Gap> missing, StopReason stop, boolean listComplete) {
    }

    private final RunContext ctx;
    private final BudgetedSource source;
    private final Consumer<Round> rounds;
    private final Map<String, Evidence> evidence = new LinkedHashMap<>();
    private final Set<String> fingerprints = new LinkedHashSet<>();
    private java.util.function.Predicate<Evidence> accept = e -> true;

    public RetrievalLoop(RunContext ctx, BudgetedSource.Source source, Consumer<Round> rounds) {
        this.ctx = ctx;
        this.source = new BudgetedSource(ctx, source);
        this.rounds = rounds;
    }

    /** 核对不通过的证据不算查到 */
    public RetrievalLoop only(java.util.function.Predicate<Evidence> accept) {
        this.accept = accept;
        return this;
    }

    /** @param subs 子问题；只有一个且就是原问题时等于一次检索 */
    public Outcome run(String original, List<QueryPlan.SubQuestion> subs) {
        return run(original, subs, List.of());
    }

    /**
     * @param conditions 问题里要另外确认的条件；查完子问题后资料里还没有的，单独再查一次
     */
    public Outcome run(String original, List<QueryPlan.SubQuestion> subs, List<String> conditions) {
        // 拆过题的，先按原问题查一次：子问题的问法可能偏，不能比普通检索拿到的资料还少
        boolean planned = subs.size() > 1 || !subs.get(0).question().equals(original);
        boolean seeded = planned && ctx.budget().remaining(Budget.Kind.RETRIEVAL) > subs.size()
                && fingerprints.add(fingerprint(original, null));
        if (seeded) {
            fetch("q0", new QuerySpec(original), new ArrayList<>());
        }
        Map<String, List<String>> found = new LinkedHashMap<>();
        List<Gap> missing = new ArrayList<>();
        StopReason halt = null;
        StopReason weak = null;
        for (QueryPlan.SubQuestion sub : ordered(subs)) {
            List<String> names = new ArrayList<>(new LinkedHashSet<>(sub.dependsOn().stream()
                    .flatMap(d -> found.getOrDefault(d, List.of()).stream()).toList()));
            if (!sub.dependsOn().isEmpty() && names.isEmpty()) {
                missing.add(new Gap(null, sub.question(), "前一步没查到对象"));
                continue;
            }
            if (names.size() > MAX_ENTITIES) {
                missing.add(new Gap(null, sub.question(), "对象超过 " + MAX_ENTITIES + " 个，其余未逐一查"));
                names = names.subList(0, MAX_ENTITIES);
            }
            List<Evidence> own = new ArrayList<>();
            List<Gap> gaps = gaps(sub, names, own);
            while (!gaps.isEmpty() && halt == null) {
                List<String> wanted = gaps.stream().map(Gap::entity).filter(e -> e != null).distinct().toList();
                // 原问题查过了，子问题就用短问句查，问句越长越查不准
                String query = query(seeded ? sub.question() : original, sub.question(), wanted);
                if (!fingerprints.add(fingerprint(query, null))) {
                    weak = StopReason.DUPLICATE_QUERY;
                    break;
                }
                Step step = fetch(sub.id(), new QuerySpec(query), own);
                if (step.stop() != null) {
                    halt = step.stop();
                } else if (step.added() == 0) {
                    weak = StopReason.NO_NEW_EVIDENCE;
                    // 别的子问题查过的证据也能补这里的缺口
                    own.addAll(step.seen());
                    gaps = gaps(sub, names, own);
                    break;
                } else {
                    own.addAll(step.seen());
                    gaps = gaps(sub, names, own);
                }
            }
            found.put(sub.id(), own.stream().map(Evidence::entityName).filter(n -> n != null).distinct().toList());
            missing.addAll(gaps);
        }
        for (String condition : QueryAnalyzer.uncovered(conditions, evidence.values().stream().map(Evidence::text).toList())) {
            if (halt == null && ctx.budget().remaining(Budget.Kind.RETRIEVAL) > 0
                    && fingerprints.add(fingerprint(condition, null))) {
                fetch("condition", new QuerySpec(condition), new ArrayList<>());
            }
        }
        return outcome(missing, halt, weak, false);
    }

    /** 无条件的枚举：按页读完 */
    public Outcome catalog(String question) {
        String cursor = null;
        StopReason halt = null;
        boolean complete = false;
        List<Evidence> own = new ArrayList<>();
        while (fingerprints.add(fingerprint(question, cursor))) {
            Step step = fetch("q1", new QuerySpec(question, cursor), own);
            if (step.stop() != null) {
                halt = step.stop();
                break;
            }
            own.addAll(step.seen());
            cursor = step.next();
            if (cursor == null) {
                complete = step.totalKnown();
                break;
            }
        }
        List<Gap> missing = complete ? List.of() : List.of(new Gap(null, question, "没有查全，只是部分结果"));
        return outcome(missing, halt, null, complete);
    }

    private record Step(List<Evidence> seen, int added, String next, boolean totalKnown, StopReason stop) {
    }

    private Step fetch(String subId, QuerySpec spec, List<Evidence> own) {
        long start = System.currentTimeMillis();
        BudgetedSource.Fetch fetch = source.fetch(spec);
        EvidencePage page = fetch.page();
        int added = 0;
        List<Evidence> seen = new ArrayList<>();
        List<Evidence> fresh = new ArrayList<>();
        if (page != null) {
            for (Evidence e : page.items()) {
                String key = e.source().kbId() + "|" + e.source().kind() + "|" + e.source().sourceId();
                Evidence known = evidence.get(key);
                if (known == null) {
                    if (!accept.test(e)) {
                        continue;
                    }
                    known = new Evidence("e" + (evidence.size() + 1), e.source(), e.entityId(), e.entityName(),
                            e.fields(), e.text(), e.truncated(), e.mediaIds());
                    evidence.put(key, known);
                    added++;
                    fresh.add(known);
                }
                if (!own.contains(known)) {
                    seen.add(known);
                }
            }
        }
        Budget budget = ctx.budget();
        rounds.accept(new Round(subId, spec.query(), page == null ? 0 : page.items().size(), added,
                System.currentTimeMillis() - start, budget.remaining(Budget.Kind.RETRIEVAL),
                budget.remaining(Budget.Kind.PAGE), budget.remaining(Budget.Kind.DATA_REQUEST), fetch.stop(), fresh));
        return new Step(seen, added, page == null ? null : page.nextCursor(), page != null && page.totalKnown(),
                fetch.stop());
    }

    private Outcome outcome(List<Gap> missing, StopReason halt, StopReason weak, boolean complete) {
        StopReason stop = halt != null ? halt
                : evidence.isEmpty() ? StopReason.NO_MATCH
                : missing.isEmpty() ? StopReason.SATISFIED
                : weak != null ? weak : StopReason.NO_NEW_EVIDENCE;
        return new Outcome(List.copyOf(evidence.values()), List.copyOf(missing), stop, complete);
    }

    /**
     * 还缺什么。这里只看字段名和原文里有没有要答的词；按对象、范围的严格核对在步骤 07。
     */
    static List<Gap> gaps(QueryPlan.SubQuestion sub, List<String> names, List<Evidence> own) {
        List<Gap> gaps = new ArrayList<>();
        if (names.isEmpty()) {
            if (own.isEmpty()) {
                gaps.add(new Gap(null, sub.question(), "没有查到"));
                return gaps;
            }
            for (String term : sub.mustAnswer()) {
                if (own.stream().noneMatch(e -> answers(e, term))) {
                    gaps.add(new Gap(null, term, "资料未说明"));
                }
            }
            return gaps;
        }
        List<String> terms = sub.mustAnswer().isEmpty() ? List.of("") : sub.mustAnswer();
        for (String name : names) {
            for (String term : terms) {
                boolean ok = own.stream()
                        .filter(e -> e.entityName() != null ? e.entityName().equals(name) : e.text().contains(name))
                        .anyMatch(e -> term.isEmpty() || answers(e, term));
                if (!ok) {
                    gaps.add(new Gap(name, term.isEmpty() ? sub.question() : term, "资料未说明"));
                }
            }
        }
        return gaps;
    }

    private static boolean answers(Evidence e, String term) {
        if ("名称".equals(term) && e.entityName() != null) {
            return true;
        }
        return e.text().contains(term)
                || e.fields().keySet().stream().anyMatch(k -> k.contains(term) || term.contains(k));
    }

    private static String query(String original, String sub, List<String> names) {
        String q = original.equals(sub) ? original : original + " " + sub;
        return names.isEmpty() ? q : q + " " + String.join(" ", names);
    }

    private String fingerprint(String query, String cursor) {
        return QueryAnalyzer.compact(query) + "|" + ctx.knowledgeBaseIds().stream().sorted().collect(Collectors.joining(","))
                + "|" + (cursor == null ? "" : cursor);
    }

    /** 依赖在前。规划校验过无环 */
    private static List<QueryPlan.SubQuestion> ordered(List<QueryPlan.SubQuestion> subs) {
        List<QueryPlan.SubQuestion> out = new ArrayList<>();
        Set<String> done = new LinkedHashSet<>();
        while (out.size() < subs.size()) {
            for (QueryPlan.SubQuestion s : subs) {
                if (!done.contains(s.id()) && done.containsAll(s.dependsOn())) {
                    out.add(s);
                    done.add(s.id());
                }
            }
        }
        return out;
    }
}
