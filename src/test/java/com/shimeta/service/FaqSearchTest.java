package com.shimeta.service;

import com.shimeta.model.KnowledgeFaq;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class FaqSearchTest {

    private static KnowledgeFaq faq(String id, String q, String a, int dayOffset) {
        KnowledgeFaq f = new KnowledgeFaq();
        f.setId(id);
        f.setQuestion(q);
        f.setAnswer(a);
        f.setCreatedAt(LocalDateTime.of(2026, 1, 1, 0, 0).plusDays(dayOffset));
        return f;
    }

    private final List<KnowledgeFaq> faqs = List.of(
            faq("f1", "消费1元积多少积分？", "普通商户 1 元积 1 分，黄金珠宝 0.5 分。", 1),
            faq("f2", "积分会过期吗？", "积分有效期 24 个月。", 2),
            faq("f3", "停车怎么收费？", "首小时 15 元；可用积分兑换停车券。", 3),
            faq("f4", "怎么连接 Wi-Fi？", "选择 MALL-Free 网络。", 4),
            faq("f5", "积分", "这是标题就叫积分的问答。", 0));

    private static List<String> ids(List<KnowledgeFaq> list) {
        return list.stream().map(KnowledgeFaq::getId).toList();
    }

    @Test
    @DisplayName("综合：问题命中排在只有答案命中的前面，问题与关键词完全相同的排最前")
    void allScopeRanksQuestionFirst() {
        assertThat(ids(FaqSearch.filter(faqs, "积分", FaqSearch.Scope.ALL)))
                .containsExactly("f5", "f2", "f1", "f3");
    }

    @Test
    @DisplayName("按问题 / 按答案：只在对应字段里找")
    void scopes() {
        assertThat(ids(FaqSearch.filter(faqs, "积分", FaqSearch.Scope.QUESTION))).containsExactly("f5", "f2", "f1");
        assertThat(ids(FaqSearch.filter(faqs, "停车券", FaqSearch.Scope.QUESTION))).isEmpty();
        assertThat(ids(FaqSearch.filter(faqs, "停车券", FaqSearch.Scope.ANSWER))).containsExactly("f3");
        assertThat(ids(FaqSearch.filter(faqs, "过期", FaqSearch.Scope.ANSWER))).isEmpty();
    }

    @Test
    @DisplayName("多个词用空格分开，每个词都要命中；可以一个在问题、一个在答案")
    void multipleTerms() {
        assertThat(ids(FaqSearch.filter(faqs, "停车 积分", FaqSearch.Scope.ALL))).containsExactly("f3");
        assertThat(ids(FaqSearch.filter(faqs, "停车 积分", FaqSearch.Scope.QUESTION))).isEmpty();
    }

    @Test
    @DisplayName("全角半角、大小写、文本里的空白都不影响")
    void normalization() {
        assertThat(ids(FaqSearch.filter(faqs, "ｗｉ－ｆｉ", FaqSearch.Scope.ALL))).containsExactly("f4");
        assertThat(ids(FaqSearch.filter(faqs, "mall-free", FaqSearch.Scope.ANSWER))).containsExactly("f4");
        assertThat(ids(FaqSearch.filter(faqs, "1元积1分", FaqSearch.Scope.ANSWER))).containsExactly("f1");
    }

    @Test
    @DisplayName("% 和 _ 按普通字符匹配；空关键词原样返回；范围参数兼容中文")
    void literalAndDefaults() {
        assertThat(FaqSearch.filter(faqs, "%", FaqSearch.Scope.ALL)).isEmpty();
        assertThat(FaqSearch.filter(faqs, "  ", FaqSearch.Scope.ALL)).isSameAs(faqs);
        assertThat(FaqSearch.Scope.parse("answer")).isEqualTo(FaqSearch.Scope.ANSWER);
        assertThat(FaqSearch.Scope.parse("问题")).isEqualTo(FaqSearch.Scope.QUESTION);
        assertThat(FaqSearch.Scope.parse(null)).isEqualTo(FaqSearch.Scope.ALL);
        assertThat(FaqSearch.Scope.parse("xxx")).isEqualTo(FaqSearch.Scope.ALL);
    }
}
