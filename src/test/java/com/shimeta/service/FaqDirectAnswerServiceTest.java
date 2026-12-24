package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** FAQ 直答匹配：精确、向量门槛、第一第二名差距、没有向量模型时只做精确 */
class FaqDirectAnswerServiceTest {

    private final KnowledgeFaqRepository faqRepository = mock(KnowledgeFaqRepository.class);
    private final KnowledgeBaseRepository kbRepository = mock(KnowledgeBaseRepository.class);
    private final List<KnowledgeFaq> faqs = new ArrayList<>();
    /** 假向量：文本 → 指定向量；没指定的文本给一个和所有 FAQ 都不相似的向量 */
    private final Map<String, float[]> vectors = new HashMap<>();
    private final AtomicInteger embedCalls = new AtomicInteger();
    private String modelKey = "m1";
    private FaqDirectAnswerService service;

    @BeforeEach
    void setUp() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb1");
        kb.setEnabled(true);
        when(kbRepository.findAllById(any())).thenReturn(List.of(kb));
        when(faqRepository.findEnabledByKnowledgeBaseIds(any())).thenAnswer(inv -> List.copyOf(faqs));
        faqs.add(faq("f1", "三丽鸥在哪？", "D区B1，铺位号 DB135。"));
        faqs.add(faq("f2", "三丽鸥几点关门？", "营业时间 10:30–22:00。"));
        faqs.add(faq("f3", "泡泡玛特在哪？", "D区B1，铺位号 DB183。"));
        vectors.put("三丽鸥在哪？", new float[]{1, 0, 0, 0});
        vectors.put("三丽鸥几点关门？", new float[]{0, 1, 0, 0});
        vectors.put("泡泡玛特在哪？", new float[]{0, 0, 1, 0});
        service = new FaqDirectAnswerService(faqRepository, kbRepository, new FaqDirectAnswerService.Embedder() {
            @Override
            public String modelKey() {
                return modelKey;
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                embedCalls.incrementAndGet();
                return texts.stream().map(t -> vectors.getOrDefault(t, new float[]{0, 0, 0, 1})).toList();
            }
        });
    }

    private static KnowledgeFaq faq(String id, String q, String a) {
        KnowledgeFaq f = new KnowledgeFaq();
        f.setId(id);
        f.setKnowledgeBaseId("kb1");
        f.setQuestion(q);
        f.setAnswer(a);
        return f;
    }

    @Test
    @DisplayName("精确：去掉空白和标点、不分全角半角后相同即命中，不调用向量模型")
    void exactMatch() {
        FaqDirectAnswerService.Outcome o = service.match(List.of("kb1"), " 三丽鸥 在哪?", 0.92);
        assertThat(o.hit()).isTrue();
        assertThat(o.match().faq().getId()).isEqualTo("f1");
        assertThat(o.match().method()).isEqualTo("exact");
        assertThat(embedCalls.get()).isZero();
    }

    @Test
    @DisplayName("向量：相似度过门槛且明显高于第二名时命中；问题向量只算一次")
    void vectorMatch() {
        vectors.put("三丽鸥的店在什么位置", new float[]{0.98f, 0.12f, 0.1f, 0});
        FaqDirectAnswerService.Outcome o = service.match(List.of("kb1"), "三丽鸥的店在什么位置", 0.92);
        assertThat(o.hit()).isTrue();
        assertThat(o.match().faq().getId()).isEqualTo("f1");
        assertThat(o.match().method()).isEqualTo("vector");
        assertThat(o.match().similarity()).isGreaterThan(0.98);
        int calls = embedCalls.get();
        service.match(List.of("kb1"), "三丽鸥的店在什么位置", 0.92);
        assertThat(embedCalls.get()).isEqualTo(calls + 1); // 第二次只算问题本身
    }

    @Test
    @DisplayName("向量：低于门槛不命中，返回最高分便于调门槛")
    void belowThreshold() {
        vectors.put("三丽鸥附近有吃饭的吗", new float[]{0.8f, 0.2f, 0, 0.56f});
        FaqDirectAnswerService.Outcome o = service.match(List.of("kb1"), "三丽鸥附近有吃饭的吗", 0.92);
        assertThat(o.hit()).isFalse();
        assertThat(o.topQuestion()).isEqualTo("三丽鸥在哪？");
        assertThat(o.topSimilarity()).isLessThan(0.92);
        assertThat(o.reason()).contains("低于门槛");
        assertThat(o.technical()).isFalse();
    }

    @Test
    @DisplayName("向量：第一名和第二名太接近（答案不同）时不直答")
    void ambiguousNotAnswered() {
        vectors.put("三丽鸥", new float[]{0.7f, 0.69f, 0, 0});
        service.setMargin(0.05);
        FaqDirectAnswerService.Outcome o = service.match(List.of("kb1"), "三丽鸥", 0.6);
        assertThat(o.hit()).isFalse();
        assertThat(o.reason()).contains("太接近");
    }

    @Test
    @DisplayName("向量：第二名答案和第一名相同（重复录入）不算竞争")
    void duplicateAnswerNotCompeting() {
        faqs.add(faq("f4", "三丽鸥在什么地方？", "D区B1，铺位号 DB135。"));
        vectors.put("三丽鸥在什么地方？", new float[]{0.99f, 0.14f, 0, 0});
        vectors.put("三丽鸥店铺位置", new float[]{1, 0.07f, 0, 0});
        FaqDirectAnswerService.Outcome o = service.match(List.of("kb1"), "三丽鸥店铺位置", 0.92);
        assertThat(o.hit()).isTrue();
        assertThat(o.match().faq().getAnswer()).contains("DB135");
    }

    /** 「迪奥在哪」：向量上和「卖什么」更像（0.84 对 0.83），都低于门槛 */
    private void diorFaqs() {
        faqs.clear();
        faqs.add(faq("d1", "迪奥在哪儿？几楼几号铺？", "A区L1L105。"));
        faqs.add(faq("d2", "迪奥是卖什么的？", "奢侈品时装。"));
        vectors.put("迪奥在哪儿？几楼几号铺？", new float[]{1, 0, 0, 0});
        vectors.put("迪奥是卖什么的？", new float[]{0.5f, 0.866f, 0, 0});
    }

    @Test
    @DisplayName("文字：短问法的字都在 FAQ 问题里时命中，不被向量分数更高的「卖什么」抢走")
    void lexicalMatch() {
        diorFaqs();
        List<String> asks = List.of("迪奥在哪", "迪奥在哪里？", "告诉我迪奥在哪", "请问迪奥在哪里呢", "你知道迪奥在哪吗", "我想问一下迪奥在哪");
        for (String q : asks) {
            vectors.put(q, new float[]{0.83f, 0.491f, 0.265f, 0});
        }
        for (String q : asks) {
            FaqDirectAnswerService.Outcome o = service.match(List.of("kb1"), q, 0.92);
            assertThat(o.hit()).as(q).isTrue();
            assertThat(o.match().faq().getId()).isEqualTo("d1");
            assertThat(o.match().method()).isEqualTo("lexical");
        }
    }

    @Test
    @DisplayName("文字匹配的规范化：去掉客套话和口头语，有意思的词不动")
    void lexicalKeyStripsFiller() {
        assertThat(FaqDirectAnswerService.lexicalKey("告诉我迪奥在哪？")).isEqualTo("迪奥在哪");
        assertThat(FaqDirectAnswerService.lexicalKey("请问，迪奥在哪里呢")).isEqualTo("迪奥在哪");
        assertThat(FaqDirectAnswerService.lexicalKey("你知道迪奥在哪吗")).isEqualTo("迪奥在哪");
        assertThat(FaqDirectAnswerService.lexicalKey("帮我查一下迪奥童装在几楼")).isEqualTo("迪奥童装在几楼");
        assertThat(FaqDirectAnswerService.lexicalKey("可以带宠物吗？")).isEqualTo("可以带宠物");
        assertThat(FaqDirectAnswerService.lexicalKey("吗")).isEqualTo("吗");
    }

    @Test
    @DisplayName("精确匹配保留小数点、负号和百分号：0.5元≠05元，-1层≠1层；其他标点照常忽略")
    void directKeyKeepsNumberSymbols() {
        assertThat(FaqDirectAnswerService.directKey("消费0.5元积几分？")).isNotEqualTo(FaqDirectAnswerService.directKey("消费05元积几分"));
        assertThat(FaqDirectAnswerService.directKey("-1层有什么")).isNotEqualTo(FaqDirectAnswerService.directKey("1层有什么"));
        assertThat(FaqDirectAnswerService.directKey("打8.5折吗")).isEqualTo("打8.5折吗");
        assertThat(FaqDirectAnswerService.directKey("满100减20%？")).isEqualTo("满100减20%");
        assertThat(FaqDirectAnswerService.directKey(" 三丽鸥 在哪?")).isEqualTo(FaqDirectAnswerService.directKey("三丽鸥在哪？"));
        assertThat(FaqDirectAnswerService.directKey("B1-L105在哪")).isEqualTo("b1l105在哪");
        assertThat(FaqDirectAnswerService.directKey("1. 怎么注册")).isEqualTo("1怎么注册");
    }

    @Test
    @DisplayName("数字提取：阿拉伯、小数、负数、汉字数字统一成数值；万象城、一下等不算数字")
    void numbersExtracted() {
        assertThat(FaqDirectAnswerService.numbers("消费1元积几分")).containsExactly("1");
        assertThat(FaqDirectAnswerService.numbers("消费一元积几分")).containsExactly("1");
        assertThat(FaqDirectAnswerService.numbers("消费10元积几分")).containsExactly("10");
        assertThat(FaqDirectAnswerService.numbers("二十五号几点关门")).containsExactly("25");
        assertThat(FaqDirectAnswerService.numbers("两点开门吗")).containsExactly("2");
        assertThat(FaqDirectAnswerService.numbers("打0.50折")).containsExactly("0.5");
        assertThat(FaqDirectAnswerService.numbers("-1层停车")).containsExactly("-1");
        assertThat(FaqDirectAnswerService.numbers("深圳湾万象城在哪，帮我看一下")).isEmpty();
        assertThat(FaqDirectAnswerService.numbers("迪奥在哪儿？几楼几号铺？")).isEmpty();
    }

    @Test
    @DisplayName("数字一致性：消费10元不直答「消费1元」，消费一元可以；只有一边带数字时不拦")
    void numbersConsistency() {
        faqs.clear();
        faqs.add(faq("p1", "消费1元积几分？", "普通商户每消费1元积1分。"));
        faqs.add(faq("p2", "停车怎么收费？", "首小时免费。"));
        vectors.put("消费1元积几分？", new float[]{1, 0, 0, 0});
        vectors.put("停车怎么收费？", new float[]{0, 1, 0, 0});
        vectors.put("消费10元，积几分", new float[]{0.97f, 0.1f, 0.22f, 0});
        vectors.put("消费一元积几分呀", new float[]{0.97f, 0.1f, 0.22f, 0});
        vectors.put("B2停车怎么收费", new float[]{0.1f, 0.97f, 0.22f, 0});

        FaqDirectAnswerService.Outcome ten = service.match(List.of("kb1"), "消费10元，积几分", 0.92);
        assertThat(ten.hit()).isFalse();
        assertThat(ten.reason()).contains("数字");

        FaqDirectAnswerService.Outcome one = service.match(List.of("kb1"), "消费一元积几分呀", 0.92);
        assertThat(one.hit()).isTrue();
        assertThat(one.match().faq().getId()).isEqualTo("p1");

        assertThat(service.match(List.of("kb1"), "B2停车怎么收费", 0.92).hit()).isTrue();
    }

    @Test
    @DisplayName("文字：问题里有 FAQ 问题没有的字、向量太低或两条一样像时不直答")
    void lexicalGuards() {
        diorFaqs();
        vectors.put("迪奥童装在哪", new float[]{0.83f, 0.491f, 0.265f, 0});
        assertThat(service.match(List.of("kb1"), "迪奥童装在哪", 0.92).hit()).isFalse();

        vectors.put("迪奥在哪", new float[]{0.6f, 0.3f, 0.742f, 0});
        assertThat(service.match(List.of("kb1"), "迪奥在哪", 0.92).hit()).isFalse();

        faqs.add(faq("d3", "迪奥在哪个区？", "A区。"));
        vectors.put("迪奥在哪个区？", new float[]{0.99f, 0, 0.141f, 0});
        vectors.put("迪奥在哪", new float[]{0.83f, 0.491f, 0.265f, 0});
        FaqDirectAnswerService.Outcome o = service.match(List.of("kb1"), "迪奥在哪", 0.92);
        assertThat(o.hit()).isFalse();
        assertThat(o.reason()).contains("文字匹配有两条接近");
    }

    @Test
    @DisplayName("启动预计算：FAQ 很多时也提前算好向量，第一次提问就能做向量和文字匹配")
    void prewarmBeforeFirstQuestion() throws Exception {
        for (int i = 0; i < FaqDirectAnswerService.SYNC_EMBED_LIMIT + 1; i++) {
            faqs.add(faq("x" + i, "问题" + i, "答案" + i));
        }
        service.prewarm(List.of("kb1"));
        for (int i = 0; i < 50 && embedCalls.get() < 3; i++) {
            Thread.sleep(20);
        }
        Thread.sleep(50);
        vectors.put("三丽鸥的店在什么位置", new float[]{0.98f, 0.12f, 0.1f, 0});
        FaqDirectAnswerService.Outcome o = service.match(List.of("kb1"), "三丽鸥的店在什么位置", 0.92);
        assertThat(o.hit()).isTrue();
        assertThat(o.match().method()).isEqualTo("vector");
    }

    @Test
    @DisplayName("没有激活的向量模型：只做精确匹配；换了向量模型后重算问题向量")
    void noModelAndModelChange() {
        modelKey = null;
        FaqDirectAnswerService.Outcome none = service.match(List.of("kb1"), "三丽鸥的店在什么位置", 0.92);
        assertThat(none.hit()).isFalse();
        assertThat(none.reason()).contains("没有激活的向量模型");
        assertThat(none.technical()).isTrue();
        assertThat(embedCalls.get()).isZero();

        modelKey = "m1";
        vectors.put("q", new float[]{1, 0, 0, 0});
        service.match(List.of("kb1"), "q", 0.92);
        int afterFirst = embedCalls.get();
        modelKey = "m2";
        service.match(List.of("kb1"), "q", 0.92);
        assertThat(embedCalls.get()).isEqualTo(afterFirst + 2); // 重算 FAQ 问题 + 问题本身
    }

    @Test
    @DisplayName("FAQ 很多时首次后台计算向量，这次只做精确匹配，不阻塞")
    void largeSetWarmsUpAsync() {
        for (int i = 0; i < FaqDirectAnswerService.SYNC_EMBED_LIMIT + 1; i++) {
            faqs.add(faq("x" + i, "问题" + i, "答案" + i));
        }
        FaqDirectAnswerService.Outcome o = service.match(List.of("kb1"), "随便问问", 0.92);
        assertThat(o.hit()).isFalse();
        assertThat(o.reason()).contains("后台计算");
    }

    @Test
    @DisplayName("向量模型调用失败：不命中，交给模型，不抛异常")
    void embedFailureFallsBack() {
        FaqDirectAnswerService failing = new FaqDirectAnswerService(faqRepository, kbRepository, new FaqDirectAnswerService.Embedder() {
            @Override
            public String modelKey() {
                return "m1";
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                throw new IllegalStateException("timeout");
            }
        });
        FaqDirectAnswerService.Outcome o = failing.match(List.of("kb1"), "三丽鸥的店在什么位置", 0.92);
        assertThat(o.hit()).isFalse();
        assertThat(o.reason()).contains("向量匹配失败");
        assertThat(o.technical()).isTrue();
        // 精确匹配不受影响
        assertThat(failing.match(List.of("kb1"), "三丽鸥在哪", 0.92).hit()).isTrue();
    }
}
