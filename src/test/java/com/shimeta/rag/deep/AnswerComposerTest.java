package com.shimeta.rag.deep;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AnswerComposerTest {

    private static final VerifiedPolicy POLICY = VerifiedPolicy.defaults();

    private static Evidence e(String id, String name, String text) {
        return new Evidence(id, new SourceRef("kb1", SourceRef.CHUNK, id, "v", null), null, name, Map.of(), text, false,
                List.of());
    }

    private static DeepRetrievalService.Result route(DeepRetrievalService.Route route, QueryPlan plan) {
        return new DeepRetrievalService.Result(route, null, null, null, plan, List.of());
    }

    private static EvidenceVerifier.Review review(EvidenceVerifier.Fact... facts) {
        return new EvidenceVerifier.Review(List.of(facts), List.of(), List.of());
    }

    private static final AnswerComposer.Model NEVER = (s, u) -> fail("不应调用模型");

    @Test
    void nothingFoundUsesMissingReplyWithoutModel() {
        var out = new RetrievalLoop.Outcome(List.of(), List.of(), StopReason.NO_MATCH, false);
        var a = AnswerComposer.compose("丁店在几层", route(DeepRetrievalService.Route.SINGLE, null), out, review(), POLICY,
                List.of(), NEVER);
        assertEquals(POLICY.missingReply(), a.text());
        assertTrue(a.used().isEmpty());
        var failed = new RetrievalLoop.Outcome(List.of(), List.of(), StopReason.SOURCE_FAILURE, false);
        assertNull(AnswerComposer.compose("q", route(DeepRetrievalService.Route.SINGLE, null), failed, review(), POLICY,
                List.of(), NEVER));
    }

    @Test
    void timeoutKeepsConfirmedPartAndNeverSaysNo() {
        var plan = new QueryPlan(List.of(new QueryPlan.SubQuestion("q1", "q", List.of("位置"), List.of())));
        var out = new RetrievalLoop.Outcome(List.of(e("e1", "甲店", "甲店 3 层"), e("e2", "乙店", "乙店")),
                List.of(new RetrievalLoop.Gap("甲店", "积分资格", "资料未说明")), StopReason.TIMEOUT, false);
        var a = AnswerComposer.compose("q", route(DeepRetrievalService.Route.PLAN, plan), out,
                review(new EvidenceVerifier.Fact("甲店", "位置", "3层", EvidenceVerifier.Polarity.YES, List.of("e1"))),
                POLICY, List.of(), NEVER);
        assertEquals("甲店，位置：3层。\n以下暂时无法确认：甲店的积分资格。", a.text());
        assertEquals(List.of("e1"), a.used().stream().map(Evidence::id).toList());

        var quiet = new VerifiedPolicy(1, Profile.AUTO, "无", false, null);
        assertEquals("甲店，位置：3层。", AnswerComposer.compose("q", route(DeepRetrievalService.Route.PLAN, plan), out,
                review(new EvidenceVerifier.Fact("甲店", "位置", "3层", EvidenceVerifier.Polarity.YES, List.of("e1"))),
                quiet, List.of(), NEVER).text());
    }

    @Test
    void sentenceWithOutsideNameIsRemovedAndConflictedEvidenceNotSent() {
        var out = new RetrievalLoop.Outcome(List.of(e("e1", "甲面馆", "甲面馆 10 点开门"), e("e2", null, "冲突内容")),
                List.of(), StopReason.SATISFIED, false);
        var review = new EvidenceVerifier.Review(List.of(),
                List.of(new EvidenceVerifier.Conflict("甲面馆", "积分", List.of("是", "否"), List.of("e2"))), List.of());
        String[] sent = new String[1];
        var a = AnswerComposer.compose("几点开门", route(DeepRetrievalService.Route.SINGLE, null), out, review, POLICY,
                List.of("甲面馆", "乙书店"), (system, user) -> {
                    sent[0] = user;
                    return "甲面馆 10 点开门。乙书店也是。";
                });
        assertTrue(a.text().startsWith("甲面馆 10 点开门。"));
        assertFalse(a.text().contains("乙书店"));
        assertTrue(a.text().contains("不一致"));
        assertFalse(sent[0].contains("冲突内容"));
        assertTrue(a.modelUsed());
    }

    @Test
    void catalogSaysWhenIncompleteAndModelFailureWithoutTemplatePropagates() {
        var out = new RetrievalLoop.Outcome(List.of(e("e1", "甲店", "甲店")), List.of(), StopReason.PAGE_LIMIT, false);
        assertTrue(AnswerComposer.compose("全部门店", route(DeepRetrievalService.Route.CATALOG, null), out, review(),
                POLICY, List.of(), NEVER).text().contains("没有查全"));
        assertThrows(IllegalStateException.class, () -> AnswerComposer.compose("q",
                route(DeepRetrievalService.Route.SINGLE, null), out, review(), POLICY, List.of(), (s, u) -> {
                    throw new IllegalStateException("超时");
                }));
        assertTrue(AnswerComposer.prompt().contains("说法不一致"));
    }
}
