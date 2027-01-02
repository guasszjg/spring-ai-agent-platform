package com.shimeta.rag.deep;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class RetrievalLoopTest {

    private static final String QUESTION = "三楼的火锅店能积分吗";
    private static final List<QueryPlan.SubQuestion> PLAN = List.of(
            new QueryPlan.SubQuestion("q2", "这些店是否参与积分", List.of("积分资格"), List.of("q1")),
            new QueryPlan.SubQuestion("q1", "三楼有哪些火锅店", List.of("名称"), List.of()));

    private final List<RetrievalLoop.Round> rounds = new ArrayList<>();
    private final List<String> queries = new ArrayList<>();

    private static Evidence item(String id, String name, Map<String, String> fields) {
        return new Evidence("x", new SourceRef("kb1", SourceRef.ENTITY, id, "v", null), id, name, fields, name, false, List.of());
    }

    private static EvidencePage page(String next, boolean totalKnown, Evidence... items) {
        return new EvidencePage(List.of(items), next, totalKnown, null);
    }

    private RetrievalLoop loop(Limits limits, Function<QuerySpec, EvidencePage> source) {
        RunContext ctx = new RunContext(null, List.of("kb1"), limits, null);
        return new RetrievalLoop(ctx, (q, extra) -> {
            queries.add(q.query());
            return source.apply(q);
        }, rounds::add);
    }

    private static final Function<QuerySpec, EvidencePage> SHOPS = q -> q.query().contains("积分资格") || q.query().contains("是否参与")
            ? page(null, true, item("p1", "甲店", Map.of("积分资格", "参与")))
            : page(null, true, item("s1", "甲店", Map.of("位置", "3楼")), item("s2", "乙店", Map.of("位置", "3楼")));

    @Test
    void secondRoundUsesNamesFromFirstAndReportsUnknownShop() {
        var out = loop(Limits.DEEP, SHOPS).run(QUESTION, PLAN);

        // 拆过题的先按原问题查一次
        assertEquals(QUESTION, queries.get(0));
        assertEquals("q1", rounds.get(1).subId());
        assertTrue(queries.get(2).contains("甲店") && queries.get(2).contains("乙店"));
        // 只缺乙店时只追着乙店查
        assertFalse(queries.get(3).contains("甲店"));
        assertEquals(List.of(new RetrievalLoop.Gap("乙店", "积分资格", "资料未说明")), out.missing());
        assertEquals(StopReason.NO_NEW_EVIDENCE, out.stop());
        assertEquals(3, out.evidence().size());
        assertEquals("e3", out.evidence().get(2).id());
    }

    @Test
    void conditionMissingFromEvidenceIsSearchedOnItsOwn() {
        var single = List.of(new QueryPlan.SubQuestion("q1", "普通商户积几分，电影票也一样吗", List.of(), List.of()));
        loop(Limits.STANDARD, q -> page(null, false, item(q.query(), null, Map.of())))
                .run("普通商户积几分，电影票也一样吗", single, List.of("电影票"));
        assertEquals(List.of("普通商户积几分，电影票也一样吗", "电影票"), queries);
    }

    @Test
    void oneRetrievalBudgetSendsNoSecondRequestAndListsGaps() {
        var out = loop(new Limits(1, 10, 30, 3, 20_000, 100), SHOPS).run(QUESTION, PLAN);

        assertEquals(1, queries.size());
        assertEquals(StopReason.RETRIEVAL_LIMIT, out.stop());
        assertEquals(List.of("甲店", "乙店"), out.missing().stream().map(RetrievalLoop.Gap::entity).toList());
    }

    @Test
    void sameResultAgainStops() {
        var out = loop(Limits.DEEP, q -> page(null, false, item("s1", "甲店", Map.of())))
                .run(QUESTION, List.of(new QueryPlan.SubQuestion("q1", QUESTION, List.of("营业时间"), List.of())));

        // 缺的东西没有变，构造出来的查询和上一次一样，不再发
        assertEquals(1, queries.size());
        assertEquals(StopReason.DUPLICATE_QUERY, out.stop());
    }

    @Test
    void singleQuestionIsOneRetrievalAndEmptyIsNoMatch() {
        var single = List.of(new QueryPlan.SubQuestion("q1", QUESTION, List.of(), List.of()));
        assertEquals(StopReason.SATISFIED, loop(Limits.STANDARD, SHOPS).run(QUESTION, single).stop());
        assertEquals(1, queries.size());
        assertEquals(StopReason.NO_MATCH, loop(Limits.STANDARD, q -> page(null, true)).run(QUESTION, single).stop());
    }

    @Test
    void catalogReadsAllPagesAndOnlyThenIsComplete() {
        var all = loop(Limits.STANDARD, q -> q.cursor() == null
                ? page("1", true, item("s1", "甲店", Map.of()))
                : page(null, true, item("s2", "乙店", Map.of()))).catalog("全部门店");
        assertTrue(all.listComplete());
        assertEquals(2, all.evidence().size());

        // 只允许读一页：标明部分结果
        var part = loop(new Limits(3, 1, 30, 3, 20_000, 100),
                q -> page("1", true, item("s1", "甲店", Map.of()))).catalog("全部门店");
        assertFalse(part.listComplete());
        assertEquals(StopReason.PAGE_LIMIT, part.stop());
        assertFalse(part.missing().isEmpty());
    }
}
