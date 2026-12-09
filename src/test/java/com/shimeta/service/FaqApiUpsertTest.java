package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.rag.cache.SemanticCacheService;
import com.shimeta.rag.dto.CreateFaqRequest;
import com.shimeta.rag.dto.UpdateFaqRequest;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 开放接口批量录入 FAQ 的逐条查重：SKIP / OVERWRITE / ADD。 */
class FaqApiUpsertTest {

    private final KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
    private final KnowledgeBaseRepository kbRepository = mock(KnowledgeBaseRepository.class);
    private final KnowledgeFaqRepository faqRepository = mock(KnowledgeFaqRepository.class);
    private final FaqIndexWorker worker = mock(FaqIndexWorker.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<SemanticCacheService> cache = mock(ObjectProvider.class);
    private final List<Object[]> rows = new ArrayList<>();
    private FaqImportService service;

    @BeforeEach
    void setUp() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb1");
        when(kbRepository.findForUpdate("kb1")).thenReturn(Optional.of(kb));
        when(faqRepository.findIdAndQuestionByKnowledgeBaseId("kb1")).thenAnswer(inv -> List.copyOf(rows));
        rows.add(new Object[]{"faq-old", "三丽鸥 在哪儿？"});
        service = new FaqImportService(kbService, kbRepository, faqRepository,
                mock(KnowledgeDocumentChunkRepository.class), mock(AuditRecorder.class), worker, cache);
    }

    private static CreateFaqRequest req(String q, String a) {
        CreateFaqRequest r = new CreateFaqRequest();
        r.setQuestion(q);
        r.setAnswer(a);
        return r;
    }

    private static KnowledgeFaq saved(String id) {
        KnowledgeFaq f = new KnowledgeFaq();
        f.setId(id);
        return f;
    }

    @Test
    @DisplayName("SKIP：问题相同（忽略空白、大小写、全角半角）时不写入，返回已有 FAQ 的 ID")
    void skipExisting() {
        // 首尾空白、全角空格、全角问号都归一化后与已有问题相同
        FaqImportService.ApiUpsertResult same = service.upsertForApi("kb1", req("  三丽鸥　在哪儿?  ", "D区B1"), "SKIP");
        assertThat(same.action()).isEqualTo(FaqImportService.ACTION_SKIPPED);
        assertThat(same.faqId()).isEqualTo("faq-old");
        verify(kbService, never()).updateFaq(anyString(), anyString(), any(UpdateFaqRequest.class));
        verify(kbService, never()).createFaq(anyString(), any(CreateFaqRequest.class));
        verify(kbRepository).findForUpdate("kb1");
    }

    @Test
    @DisplayName("SKIP：没有重复时正常新增")
    void createWhenNew() {
        when(kbService.createFaq(eq("kb1"), any(CreateFaqRequest.class))).thenReturn(saved("faq-new"));
        FaqImportService.ApiUpsertResult r = service.upsertForApi("kb1", req("泡泡玛特在哪", "D区B1 DB183"), "SKIP");
        assertThat(r.action()).isEqualTo(FaqImportService.ACTION_CREATED);
        assertThat(r.faqId()).isEqualTo("faq-new");
    }

    @Test
    @DisplayName("OVERWRITE：整条替换已有 FAQ，没传的图片视频视为清空，并清语义缓存")
    void overwriteExisting() {
        KnowledgeFaq updated = saved("faq-old");
        updated.setIndexStatus(KnowledgeFaq.INDEX_INDEXED);
        when(kbService.updateFaq(eq("kb1"), eq("faq-old"), any(UpdateFaqRequest.class))).thenReturn(updated);
        CreateFaqRequest r = req("三丽鸥 在哪儿？", "D区B1 DB135");
        r.setCategory("商户");

        FaqImportService.ApiUpsertResult res = service.upsertForApi("kb1", r, "OVERWRITE");

        assertThat(res.action()).isEqualTo(FaqImportService.ACTION_UPDATED);
        assertThat(res.faqId()).isEqualTo("faq-old");
        ArgumentCaptor<UpdateFaqRequest> cap = ArgumentCaptor.forClass(UpdateFaqRequest.class);
        verify(kbService).updateFaq(eq("kb1"), eq("faq-old"), cap.capture());
        assertThat(cap.getValue().getAnswer()).isEqualTo("D区B1 DB135");
        assertThat(cap.getValue().getCategory()).isEqualTo("商户");
        assertThat(cap.getValue().getImageUrls()).isEmpty();
        assertThat(cap.getValue().getVideoUrls()).isEmpty();
        verify(kbService, never()).createFaq(anyString(), any(CreateFaqRequest.class));
        verify(worker).clearCacheLater("kb1");
    }

    @Test
    @DisplayName("OVERWRITE：答案为空时拒绝，不会把旧答案保留下来冒充成功")
    void overwriteBlankAnswerRejected() {
        assertThatThrownBy(() -> service.upsertForApi("kb1", req("三丽鸥 在哪儿？", " "), "OVERWRITE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("答案不能为空");
        verify(kbService, never()).updateFaq(anyString(), anyString(), any(UpdateFaqRequest.class));
    }

    @Test
    @DisplayName("ADD：不查重，直接新增")
    void addIgnoresDuplicates() {
        when(kbService.createFaq(eq("kb1"), any(CreateFaqRequest.class))).thenReturn(saved("faq-2"));
        FaqImportService.ApiUpsertResult r = service.upsertForApi("kb1", req("三丽鸥 在哪儿？", "x"), "ADD");
        assertThat(r.action()).isEqualTo(FaqImportService.ACTION_CREATED);
        verify(faqRepository, never()).findIdAndQuestionByKnowledgeBaseId(anyString());
    }

    @Test
    @DisplayName("重复处理方式：默认 SKIP，大小写不敏感，非法值报错")
    void normalizeMode() {
        assertThat(FaqImportService.normalizeDuplicateMode(null)).isEqualTo("SKIP");
        assertThat(FaqImportService.normalizeDuplicateMode(" overwrite ")).isEqualTo("OVERWRITE");
        assertThatThrownBy(() -> FaqImportService.normalizeDuplicateMode("REPLACE"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
