package com.shimeta.rag.deep;

import com.shimeta.model.RagSourcePolicy;
import com.shimeta.service.entity.EntityQuery;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class EvidenceVerifierTest {

    private static Evidence e(String id, String name, Map<String, String> fields, String text) {
        return new Evidence(id, new SourceRef("kb1", SourceRef.CHUNK, id, "v", null), null, name, fields, text, false,
                List.of());
    }

    private static EvidenceVerifier verifier(String question, String... names) {
        var named = java.util.Arrays.stream(names).map(n -> new EntityQuery.Candidate(n, "kb1", n, null, null,
                Map.of(), Set.of(), Set.of(), Map.of())).toList();
        return new EvidenceVerifier(question, named, List.of(), x -> x.id().startsWith("high") ? 80 : 50);
    }

    private static List<QueryPlan.SubQuestion> ask(String term) {
        return List.of(new QueryPlan.SubQuestion("q1", "q", List.of(term), List.of()));
    }

    @Test
    void unknownNameCannotBorrowAnotherShopsLocation() {
        EvidenceVerifier v = verifier("丁店在几层");
        assertFalse(v.accept(e("1", "甲店", Map.of("位置", "3层"), "【甲店】位置：3层")));
        assertFalse(v.accept(e("2", null, Map.of(), "乙店在 2 层")));
        assertTrue(v.accept(e("3", null, Map.of(), "丁店已撤场")));
        assertEquals(2, v.dropped().size());
    }

    @Test
    void otherObjectAndOtherModelAreDropped() {
        assertFalse(verifier("甲店几点开门", "甲店").accept(e("1", "乙店", Map.of(), "乙店 10 点")));
        assertTrue(verifier("甲店几点开门", "甲店").accept(e("2", null, Map.of(), "全场 10 点开门")));
        assertFalse(verifier("X100 怎么重置").accept(e("3", null, Map.of(), "X200 长按电源键")));
        assertTrue(verifier("X100 怎么重置").accept(e("4", null, Map.of(), "X100 长按电源键")));
    }

    @Test
    void sameAuthorityDisagreementIsAConflictAndHigherAuthorityWins() {
        Evidence yes = e("1", "甲店", Map.of("积分资格", "参与"), "a");
        Evidence no = e("2", "甲店", Map.of("积分资格", "不参与"), "b");
        var tie = verifier("甲店能积分吗", "甲店").review(ask("积分资格"), List.of(yes, no));
        assertEquals(1, tie.conflicts().size());
        assertTrue(tie.facts().isEmpty());

        Evidence boss = e("high", "甲店", Map.of("积分资格", "不参与"), "c");
        var ranked = verifier("甲店能积分吗", "甲店").review(ask("积分资格"), List.of(yes, boss));
        assertTrue(ranked.conflicts().isEmpty());
        assertEquals("不参与", ranked.facts().get(0).value());
        assertEquals(EvidenceVerifier.Polarity.NO, ranked.facts().get(0).polarity());
    }

    @Test
    void negationKeptWholeAndMissingIsNotNo() {
        var r = verifier("能退吗").review(ask("退货"),
                List.of(e("1", null, Map.of(), "特价商品不支持退货。其他说明"), e("2", null, Map.of(), "营业时间 10 点")));
        assertEquals("特价商品不支持退货", r.facts().get(0).value());
        assertTrue(verifier("能换吗").review(ask("换货"), List.of(e("3", null, Map.of(), "可退货"))).facts().isEmpty());
    }

    @Test
    void sameNameShopsInOneDocumentAreNotAConflictAndDaysAreNotAPlace() {
        SourceRef a = new SourceRef("kb1", SourceRef.ENTITY, "1", "v", "甲店", "doc1");
        SourceRef b = new SourceRef("kb1", SourceRef.ENTITY, "2", "v", "甲店", "doc1");
        var out = verifier("甲店在几层", "甲店").review(ask("楼层"), List.of(
                new Evidence("1", a, null, "甲店", Map.of("楼层", "L3"), "x", false, List.of()),
                new Evidence("2", b, null, "甲店", Map.of("楼层", "L2"), "y", false, List.of())));
        assertTrue(out.conflicts().isEmpty());
        assertEquals(List.of("L3", "L2"), out.facts().stream().map(EvidenceVerifier.Fact::value).toList());
        // 「几天内」不是问位置
        assertTrue(verifier("报销要在几天内提交").accept(e("3", null, Map.of(), "15 天内提交")));
        assertTrue(verifier("己咖啡和戊书屋都在几层").accept(e("4", null, Map.of(), "己咖啡在 1 层")));
    }

    @Test
    void askingTwoModelsKeepsBothAndSimilarModelsDiffer() {
        EvidenceVerifier both = verifier("X100 和 X100S 的电源能通用吗");
        assertTrue(both.accept(e("1", null, Map.of(), "X100 电源 12V 2A")));
        assertTrue(both.accept(e("2", null, Map.of(), "X100S 电源 12V 3A")));
        assertFalse(both.accept(e("3", null, Map.of(), "X200 电源 19V 3A")));
        assertFalse(verifier("X100 怎么重置").accept(e("4", null, Map.of(), "X100S 长按重置")));
    }

    @Test
    void policyOnlyUsableInsideItsPeriod() {
        RagSourcePolicy p = new RagSourcePolicy();
        p.setValidFrom(LocalDateTime.of(2027, 1, 10, 0, 0));
        p.setValidUntil(LocalDateTime.of(2027, 1, 20, 0, 0));
        assertFalse(p.usableAt(LocalDateTime.of(2027, 1, 9, 23, 59)));
        assertTrue(p.usableAt(LocalDateTime.of(2027, 1, 15, 12, 0)));
        assertFalse(p.usableAt(LocalDateTime.of(2027, 1, 20, 0, 1)));
        p.setValidFrom(null);
        p.setValidUntil(null);
        p.setUsable(false);
        assertFalse(p.usableAt(LocalDateTime.now()));
    }
}
