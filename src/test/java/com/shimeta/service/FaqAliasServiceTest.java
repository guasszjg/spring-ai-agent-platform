package com.shimeta.service;

import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.KnowledgeFaqAlias;
import com.shimeta.repository.KnowledgeFaqAliasRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** v2.1.0 A：相似问法的规范化、去重、数量上限、冲突检查与保存 */
class FaqAliasServiceTest {

    private final KnowledgeFaqAliasRepository aliasRepository = mock(KnowledgeFaqAliasRepository.class);
    private final KnowledgeFaqRepository faqRepository = mock(KnowledgeFaqRepository.class);
    private final List<KnowledgeFaqAlias> stored = new ArrayList<>();
    private final List<Object[]> standard = new ArrayList<>();
    private FaqAliasService service;
    private KnowledgeFaq self;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        service = new FaqAliasService(aliasRepository, faqRepository);
        self = new KnowledgeFaq();
        self.setId("f1");
        self.setKnowledgeBaseId("kb1");
        self.setQuestion("消费1元积几分？");
        standard.add(new Object[]{"f1", "消费1元积几分？"});
        standard.add(new Object[]{"f2", "停车怎么收费？"});
        when(faqRepository.findIdAndQuestionByKnowledgeBaseId("kb1")).thenAnswer(inv -> List.copyOf(standard));
        when(aliasRepository.findByKnowledgeBaseId("kb1")).thenAnswer(inv -> List.copyOf(stored));
        when(aliasRepository.findByFaqIdOrderByCreatedAtAscIdAsc(anyString())).thenAnswer(inv ->
                stored.stream().filter(a -> a.getFaqId().equals(inv.getArgument(0))).toList());
        when(aliasRepository.saveAll(any())).thenAnswer(inv -> {
            for (KnowledgeFaqAlias a : (Iterable<KnowledgeFaqAlias>) inv.getArgument(0)) {
                if (!stored.contains(a)) {
                    if (a.getId() == null) {
                        a.setId("a" + stored.size());
                    }
                    stored.add(a);
                }
            }
            return null;
        });
        doAnswer(inv -> {
            stored.removeAll((Collection<KnowledgeFaqAlias>) inv.getArgument(0));
            return null;
        }).when(aliasRepository).deleteAll(any());
    }

    private void otherAlias(String faqId, String q) {
        KnowledgeFaqAlias a = new KnowledgeFaqAlias();
        a.setId("o" + stored.size());
        a.setFaqId(faqId);
        a.setKnowledgeBaseId("kb1");
        a.setQuestion(q);
        a.setStrictKey(FaqDirectAnswerService.strictKey(q));
        stored.add(a);
    }

    @Test
    @DisplayName("去空白和重复，与标准问相同的去掉，保留原始写法")
    void normalizesAndDedupes() {
        FaqAliasService.Result r = service.replace(self, List.of("  消费一元 积几分 ", "消费一元积几分？", "消费1元，积几分", "", "一块钱积几分"),
                "u1", KnowledgeFaqAlias.SOURCE_MANUAL);
        assertThat(r.aliases()).containsExactly("消费一元 积几分", "一块钱积几分");
        assertThat(stored).hasSize(2);
        assertThat(stored.get(0).getStrictKey()).isEqualTo("消费一元积几分");
    }

    @Test
    @DisplayName("和另一条 FAQ 的标准问或别名相同就拒绝，并指出是哪一条")
    void conflictsRejected() {
        assertThatThrownBy(() -> service.replace(self, List.of("停车怎么收费"), "u1", null))
                .isInstanceOf(FaqAliasService.AliasConflictException.class)
                .hasMessageContaining("停车怎么收费？").hasMessageContaining("标准问");
        otherAlias("f2", "停车费多少");
        assertThatThrownBy(() -> service.replace(self, List.of("停车费多少？"), "u1", null))
                .isInstanceOf(FaqAliasService.AliasConflictException.class)
                .hasMessageContaining("相似问法");
    }

    @Test
    @DisplayName("超过数量上限明确报错，不悄悄截断")
    void limitEnforced() {
        service.setMaxAliases(2);
        assertThatThrownBy(() -> service.replace(self, List.of("a1", "a2", "a3"), "u1", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("最多 2 个");
        assertThat(stored).isEmpty();
    }

    @Test
    @DisplayName("只差型号连接符时不拦截，但给出提示")
    void looseCollisionWarns() {
        standard.add(new Object[]{"f3", "B1L105在哪"});
        FaqAliasService.Result r = service.replace(self, List.of("B1-L105在哪"), "u1", null);
        assertThat(r.aliases()).containsExactly("B1-L105在哪");
        assertThat(r.warnings()).singleElement().asString().contains("只差符号");
    }

    @Test
    @DisplayName("替换：保留没变的、加上新的、删掉去掉的")
    void replaceKeepsAddsRemoves() {
        service.replace(self, List.of("一块钱积几分", "消费一元积几分"), "u1", null);
        KnowledgeFaqAlias kept = stored.get(0);
        service.replace(self, List.of("一块钱积几分", "花一元钱积多少分"), "u1", null);
        assertThat(stored).extracting(KnowledgeFaqAlias::getQuestion).containsExactly("一块钱积几分", "花一元钱积多少分");
        assertThat(stored.get(0)).isSameAs(kept);
        service.replace(self, List.of(), "u1", null);
        assertThat(stored).isEmpty();
    }

    @Test
    @DisplayName("改标准问：与别的 FAQ 的别名相同时拒绝；与自己的别名相同时去掉那个别名")
    void standardQuestionChecked() {
        otherAlias("f2", "停车费多少");
        assertThatThrownBy(() -> service.checkStandardQuestion(self, "停车费多少？"))
                .isInstanceOf(FaqAliasService.AliasConflictException.class);
        service.replace(self, List.of("一块钱积几分"), "u1", null);
        KnowledgeFaqAlias own = stored.stream().filter(a -> a.getFaqId().equals("f1")).findFirst().orElseThrow();
        service.checkStandardQuestion(self, "一块钱积几分？");
        org.mockito.Mockito.verify(aliasRepository).delete(own);
    }
}
