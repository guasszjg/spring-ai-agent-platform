package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.KnowledgeFaqAlias;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeFaqAliasRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** v2.1.0 A+B：多问一答、严格键、候选冲突、仅按审核问法直答、问题向量持久化、诊断 */
class FaqDirectAliasTest {

    private final KnowledgeFaqRepository faqRepository = mock(KnowledgeFaqRepository.class);
    private final KnowledgeBaseRepository kbRepository = mock(KnowledgeBaseRepository.class);
    private final KnowledgeFaqAliasRepository aliasRepository = mock(KnowledgeFaqAliasRepository.class);
    private final List<KnowledgeFaq> faqs = new ArrayList<>();
    private final List<KnowledgeFaqAlias> aliases = new ArrayList<>();
    private final Map<String, float[]> vectors = new HashMap<>();
    private final List<String> embedded = new ArrayList<>();
    private final MemoryStore store = new MemoryStore();

    /** 持久化的假实现：知识库|指纹 → (id → 向量) */
    static class MemoryStore implements FaqDirectAnswerService.VectorStore {
        final Map<String, Map<String, float[]>> data = new ConcurrentHashMap<>();
        final AtomicInteger saves = new AtomicInteger();

        @Override
        public Map<String, float[]> load(String kb, String fp) {
            return new HashMap<>(data.getOrDefault(kb + "|" + fp, Map.of()));
        }

        @Override
        public void save(String kb, String fp, Map<String, float[]> v) {
            saves.incrementAndGet();
            data.computeIfAbsent(kb + "|" + fp, k -> new ConcurrentHashMap<>()).putAll(v);
        }

        @Override
        public int prune(String kb, Set<String> live) {
            int n = 0;
            for (Map.Entry<String, Map<String, float[]>> e : data.entrySet()) {
                if (e.getKey().startsWith(kb + "|")) {
                    int before = e.getValue().size();
                    e.getValue().keySet().retainAll(live);
                    n += before - e.getValue().size();
                }
            }
            return n;
        }
    }

    @BeforeEach
    void setUp() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb1");
        kb.setEnabled(true);
        when(kbRepository.findAllById(any())).thenReturn(List.of(kb));
        when(faqRepository.findEnabledByKnowledgeBaseIds(any())).thenAnswer(inv -> List.copyOf(faqs));
        when(aliasRepository.findActiveByKnowledgeBaseIds(any())).thenAnswer(inv -> List.copyOf(aliases));
    }

    private FaqDirectAnswerService newService() {
        FaqDirectAnswerService s = new FaqDirectAnswerService(faqRepository, kbRepository, new FaqDirectAnswerService.Embedder() {
            @Override
            public String modelKey() {
                return "m1";
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                embedded.addAll(texts);
                return texts.stream().map(t -> vectors.getOrDefault(t, new float[]{0, 0, 0, 1})).toList();
            }
        });
        s.setAliasRepository(aliasRepository);
        s.setVectorStore(store);
        return s;
    }

    private KnowledgeFaq faq(String id, String q, String a) {
        KnowledgeFaq f = new KnowledgeFaq();
        f.setId(id);
        f.setKnowledgeBaseId("kb1");
        f.setQuestion(q);
        f.setAnswer(a);
        faqs.add(f);
        return f;
    }

    private void alias(String faqId, String q) {
        KnowledgeFaqAlias a = new KnowledgeFaqAlias();
        a.setId("a" + aliases.size());
        a.setFaqId(faqId);
        a.setKnowledgeBaseId("kb1");
        a.setQuestion(q);
        a.setStrictKey(FaqDirectAnswerService.strictKey(q));
        aliases.add(a);
    }

    @Test
    @DisplayName("别名精确命中：录入「消费一元积几分」后精确返回标准答案，不调用向量模型")
    void aliasExactHit() {
        faq("p1", "消费1元积几分？", "普通商户每消费1元积1分。");
        alias("p1", "消费一元积几分");
        FaqDirectAnswerService.Outcome o = newService().match(List.of("kb1"), "消费一元，积几分？", 0.92);
        assertThat(o.hit()).isTrue();
        assertThat(o.match().method()).isEqualTo("exact");
        assertThat(o.match().matchedQuestion()).isEqualTo("消费一元积几分");
        assertThat(o.match().viaAlias()).isTrue();
        assertThat(o.match().faq().getAnswer()).contains("积1分");
        assertThat(o.reason()).contains("相似问法");
        assertThat(o.diagnostics().get("vector")).isEqualTo(FaqDirectAnswerService.NOT_RUN);
        assertThat(o.diagnostics().get("lexical")).isEqualTo(FaqDirectAnswerService.NOT_RUN);
        assertThat(embedded).isEmpty();
    }

    @Test
    @DisplayName("严格键保留型号连接符；仅按审核问法直答的条目不走兼容精确匹配")
    void strictKeyAndStrictOnly() {
        assertThat(FaqDirectAnswerService.strictKey("B1-L105在哪")).isEqualTo("b1-l105在哪");
        assertThat(FaqDirectAnswerService.strictKey("B1L105 在哪？")).isEqualTo("b1l105在哪");
        assertThat(FaqDirectAnswerService.strictKey("-1层有什么")).isEqualTo("-1层有什么");
        assertThat(FaqDirectAnswerService.strictKey("打8.5折吗？")).isEqualTo("打8.5折吗");

        KnowledgeFaq f = faq("s1", "B1L105在哪", "B1 层 105 号。");
        f.setDirectStrict(true);
        FaqDirectAnswerService s = newService();
        assertThat(s.match(List.of("kb1"), "B1L105在哪？", 0.92).hit()).isTrue();
        FaqDirectAnswerService.Outcome loose = s.match(List.of("kb1"), "B1-L105在哪", 0.92);
        assertThat(loose.hit()).isFalse();

        f.setDirectStrict(false);
        assertThat(s.match(List.of("kb1"), "B1-L105在哪", 0.92).hit()).isTrue();
    }

    @Test
    @DisplayName("候选冲突：同一个问法指向答案不同的两条 FAQ 时不直答，也不让向量匹配绕开")
    void conflictNotAnswered() {
        faq("c1", "停车怎么收费？", "首小时免费。");
        faq("c2", "停车收费标准", "每小时 10 元。");
        alias("c2", "停车怎么收费");
        FaqDirectAnswerService.Outcome o = newService().match(List.of("kb1"), "停车怎么收费", 0.92);
        assertThat(o.hit()).isFalse();
        assertThat(o.technical()).isFalse();
        assertThat(o.reason()).contains("候选冲突");
        assertThat(o.diagnostics().get("exact")).isEqualTo("候选冲突");
        assertThat(embedded).isEmpty();
    }

    @Test
    @DisplayName("同一个问法对应答案相同的重复 FAQ 不算冲突")
    void duplicateSameAnswerNotConflict() {
        faq("d1", "几点开门？", "10:00 开门。");
        faq("d2", "几点开门", "10:00 开门。");
        assertThat(newService().match(List.of("kb1"), "几点开门", 0.92).hit()).isTrue();
    }

    @Test
    @DisplayName("仅按审核问法直答：向量最接近的是受保护条目时不直答，也不顺延到低分条目")
    void protectedTopNotFallThrough() {
        KnowledgeFaq p = faq("v1", "儿童可以办会员吗？", "未满18周岁由监护人陪同办理。");
        p.setDirectStrict(true);
        faq("v2", "怎么注册会员？", "扫码注册。");
        vectors.put("儿童可以办会员吗？", new float[]{1, 0, 0, 0});
        vectors.put("怎么注册会员？", new float[]{0, 1, 0, 0});
        vectors.put("小孩能办会员不", new float[]{0.97f, 0.1f, 0.22f, 0});
        FaqDirectAnswerService.Outcome o = newService().match(List.of("kb1"), "小孩能办会员不", 0.92);
        assertThat(o.hit()).isFalse();
        assertThat(o.reason()).contains("只按审核问法直答");
        assertThat(o.diagnostics().get("lexical")).isEqualTo(FaqDirectAnswerService.NOT_RUN);
    }

    @Test
    @DisplayName("向量命中别名；同一 FAQ 的多个问法不互相挤占第二名")
    void aliasesDoNotCompete() {
        faq("f1", "三丽鸥在哪？", "D区B1。");
        faq("f2", "三丽鸥几点关门？", "22:00。");
        alias("f1", "三丽鸥店铺位置");
        alias("f1", "三丽鸥在什么地方");
        vectors.put("三丽鸥在哪？", new float[]{0.96f, 0.28f, 0, 0});
        vectors.put("三丽鸥店铺位置", new float[]{1, 0, 0, 0});
        vectors.put("三丽鸥在什么地方", new float[]{0.99f, 0.14f, 0, 0});
        vectors.put("三丽鸥几点关门？", new float[]{0, 1, 0, 0});
        vectors.put("三丽鸥门店位置", new float[]{1, 0.02f, 0, 0});
        FaqDirectAnswerService.Outcome o = newService().match(List.of("kb1"), "三丽鸥门店位置", 0.92);
        assertThat(o.hit()).isTrue();
        assertThat(o.match().method()).isEqualTo("vector");
        assertThat(o.match().matchedQuestion()).isEqualTo("三丽鸥店铺位置");
        assertThat(o.topQuestion()).isEqualTo("三丽鸥在哪？");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cands = (List<Map<String, Object>>) o.diagnostics().get("candidates");
        assertThat(cands).hasSize(2);
        assertThat(cands.get(1).get("faqId")).isEqualTo("f2");
    }

    @Test
    @DisplayName("正文相同但图片不同视为不同回答，分数接近时交给模型")
    void sameTextDifferentMediaCompetes() {
        KnowledgeFaq a = faq("m1", "洗手间在哪？", "每层都有。");
        a.setImageUrls("[\"/a.png\"]");
        KnowledgeFaq b = faq("m2", "卫生间在哪？", "每层都有。");
        b.setImageUrls("[\"/b.png\"]");
        vectors.put("洗手间在哪？", new float[]{1, 0, 0, 0});
        vectors.put("卫生间在哪？", new float[]{0.99f, 0.141f, 0, 0});
        vectors.put("厕所在哪", new float[]{0.995f, 0.1f, 0, 0});
        FaqDirectAnswerService.Outcome o = newService().match(List.of("kb1"), "厕所在哪", 0.92);
        assertThat(o.hit()).isFalse();
        assertThat(o.reason()).contains("太接近");
    }

    @Test
    @DisplayName("问题向量持久化：重启（新实例）后直接读回，不再向模型提交 FAQ 问法；改一个问法只算这一条")
    void vectorsPersistAcrossRestart() {
        faq("f1", "三丽鸥在哪？", "D区B1。");
        faq("f2", "三丽鸥几点关门？", "22:00。");
        vectors.put("三丽鸥在哪？", new float[]{1, 0, 0, 0});
        vectors.put("三丽鸥几点关门？", new float[]{0, 1, 0, 0});
        vectors.put("三丽鸥的店在什么位置", new float[]{0.98f, 0.12f, 0.1f, 0});

        assertThat(newService().match(List.of("kb1"), "三丽鸥的店在什么位置", 0.92).hit()).isTrue();
        assertThat(embedded).contains("三丽鸥在哪？", "三丽鸥几点关门？");
        assertThat(store.saves.get()).isPositive();

        embedded.clear();
        FaqDirectAnswerService restarted = newService();
        assertThat(restarted.match(List.of("kb1"), "三丽鸥的店在什么位置", 0.92).hit()).isTrue();
        assertThat(embedded).containsExactly("三丽鸥的店在什么位置");

        embedded.clear();
        alias("f1", "三丽鸥店铺位置");
        restarted.match(List.of("kb1"), "三丽鸥的店在什么位置", 0.92);
        assertThat(embedded).containsExactly("三丽鸥店铺位置", "三丽鸥的店在什么位置");
    }

    @Test
    @DisplayName("改答案不重算问题向量")
    void answerChangeKeepsVectors() {
        KnowledgeFaq f = faq("f1", "三丽鸥在哪？", "D区B1。");
        vectors.put("三丽鸥的店在什么位置", new float[]{1, 0, 0, 0});
        FaqDirectAnswerService s = newService();
        s.match(List.of("kb1"), "三丽鸥的店在什么位置", 0.5);
        embedded.clear();
        f.setAnswer("搬到了 L2。");
        FaqDirectAnswerService.Outcome o = s.match(List.of("kb1"), "三丽鸥的店在什么位置", 0.5);
        assertThat(embedded).containsExactly("三丽鸥的店在什么位置");
        assertThat(o.hit()).isFalse(); // 未知向量和 FAQ 正交，只验证没有重算
    }

    @Test
    @DisplayName("问法总数超过上限时明确提示，不悄悄只做精确匹配")
    void overLimitIsExplicit() {
        faq("f1", "a问题", "1");
        faq("f2", "b问题", "2");
        alias("f1", "a的另一种问法");
        FaqDirectAnswerService s = newService();
        s.setMaxVectorQuestions(2);
        FaqDirectAnswerService.Outcome o = s.match(List.of("kb1"), "随便问问", 0.92);
        assertThat(o.hit()).isFalse();
        assertThat(o.technical()).isTrue();
        assertThat(o.reason()).contains("问法共 3 条").contains("上限 2");
        assertThat(o.diagnostics().get("vectorStatus")).isEqualTo("超过上限");
    }

    @Test
    @DisplayName("别名的数字也要一致：「消费10元」不直答「一元」别名")
    void aliasNumbersChecked() {
        faq("p1", "消费1元积几分？", "积1分。");
        alias("p1", "消费一元能积多少分");
        vectors.put("消费1元积几分？", new float[]{0.9f, 0.436f, 0, 0});
        vectors.put("消费一元能积多少分", new float[]{1, 0, 0, 0});
        vectors.put("消费10元能积多少分", new float[]{0.99f, 0.141f, 0, 0});
        FaqDirectAnswerService.Outcome o = newService().match(List.of("kb1"), "消费10元能积多少分", 0.92);
        assertThat(o.hit()).isFalse();
        assertThat(o.reason()).contains("数字");
    }

    @Test
    @DisplayName("预计算后清理不再使用的旧向量")
    void prewarmPrunesStale() throws Exception {
        faq("f1", "三丽鸥在哪？", "D区B1。");
        FaqDirectAnswerService s = newService();
        s.match(List.of("kb1"), "随便", 0.92);
        String fp = FaqDirectAnswerService.fingerprint("m1");
        store.data.get("kb1|" + fp).put("stale", new float[]{1, 0, 0, 0});
        s.prewarm(List.of("kb1"));
        assertThat(store.data.get("kb1|" + fp)).doesNotContainKey("stale").hasSize(1);
    }

    @Test
    @DisplayName("端点去敏：去掉账号和查询串")
    void safeEndpoint() {
        assertThat(FaqDirectAnswerService.safeEndpoint("http://u:p@127.0.0.1:8001/v1/?key=abc"))
                .isEqualTo("http://127.0.0.1:8001/v1");
    }
}
