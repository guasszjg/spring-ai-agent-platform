package com.shimeta.rag.deep;

import com.shimeta.model.KnowledgeFaq;
import com.shimeta.service.FaqDirectAnswerService;
import com.shimeta.service.entity.KnowledgeEntityService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DeepRoutingTest {

    private final FaqDirectAnswerService faqs = mock(FaqDirectAnswerService.class);
    private final DeepRetrievalService service = new DeepRetrievalService(faqs, mock(KnowledgeEntityService.class));
    private final AtomicInteger modelCalls = new AtomicInteger();

    private DeepRetrievalService.Result route(String question, String reply) {
        RunContext ctx = new RunContext(null, List.of("kb1"), Limits.STANDARD, null);
        return service.route(ctx, question, 0.9, (s, u, t) -> {
            modelCalls.incrementAndGet();
            return reply;
        });
    }

    private void faqHits() {
        KnowledgeFaq faq = new KnowledgeFaq();
        faq.setQuestion("普通商户消费 1 元积几分");
        faq.setAnswer("普通商户每消费 1 元积 1 分，特殊业态除外。");
        var match = new FaqDirectAnswerService.Match(faq, "EXACT", 1.0, null, List.of(), List.of());
        when(faqs.match(anyList(), anyString(), anyDouble()))
                .thenReturn(new FaqDirectAnswerService.Outcome(match, null, 1.0, faq.getQuestion(), 1));
    }

    @Test
    void fullFaqHitAnswersWithoutModel() {
        faqHits();
        assertEquals(DeepRetrievalService.Route.FAQ_DIRECT, route("普通商户消费1元积几分", null).route());
        assertEquals(0, modelCalls.get());
    }

    @Test
    void uncoveredConditionStopsDirectAnswer() {
        faqHits();
        var r = route("普通商户消费 1 元积几分，电影票也一样吗", null);
        assertEquals(DeepRetrievalService.Route.SINGLE, r.route());
        assertEquals(List.of("1元", "电影票"), r.analysis().conditions());
        assertTrue(r.notes().get(0).contains("电影票"));
    }

    @Test
    void invalidPlanFallsBackAndSaysSo() {
        var r = route("甲店和乙店分别几点开门", "我觉得可以这样查");
        assertEquals(DeepRetrievalService.Route.PLAN, r.route());
        assertNull(r.plan());
        assertEquals(1, modelCalls.get());
        assertTrue(r.notes().get(0).contains("不合法"));
    }

    @Test
    void greetingAndPlainListNeedNoModel() {
        assertEquals(DeepRetrievalService.Route.CHITCHAT, route("你好！", null).route());
        assertEquals(DeepRetrievalService.Route.CATALOG, route("有哪些门店", null).route());
        assertEquals(0, modelCalls.get());
    }

    @Test
    void twoQuestionsSeparatedByCommaAreCompound() {
        assertEquals(QueryShape.COMPOUND, QueryAnalyzer.analyze("X100 黑屏怎么办，适配器坏了能保修吗").shape());
        assertEquals(QueryShape.COMPOUND, QueryAnalyzer.analyze("丙店几点开门，能积分吗").shape());
        // 前半句只是交代身份
        assertEquals(QueryShape.SIMPLE, QueryAnalyzer.analyze("我是销售部的，住 500 元一晚能报吗").shape());
    }

    @Test
    void planValidation() {
        String ok = "```json\n{\"subQuestions\":[{\"id\":\"q1\",\"question\":\"3楼不辣的店\"},"
                + "{\"id\":\"q2\",\"question\":\"这些店积分吗\",\"dependsOn\":[\"q1\"]}]}\n```";
        assertEquals(2, QueryPlan.parse(ok, "3楼不辣的店能积分吗").subQuestions().size());
        // 丢了数字、依赖成环、超过 3 项、依赖不存在
        assertNull(QueryPlan.parse(ok, "4楼不辣的店能积分吗"));
        assertNull(QueryPlan.parse("{\"subQuestions\":[{\"id\":\"a\",\"question\":\"x\",\"dependsOn\":[\"a\"]}]}", "x"));
        assertNull(QueryPlan.parse("{\"subQuestions\":[{\"id\":\"a\",\"question\":\"x\",\"dependsOn\":[\"z\"]}]}", "x"));
        String four = "{\"subQuestions\":[" + "{\"id\":\"1\",\"question\":\"x\"},".repeat(3) + "{\"id\":\"4\",\"question\":\"x\"}]}";
        assertNull(QueryPlan.parse(four, "x"));
        assertTrue(DeepRetrievalService.prompt().contains("subQuestions"));
    }
}