package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeQaCandidate;
import com.shimeta.model.KnowledgeQaJob;
import com.shimeta.model.LlmProvider;
import com.shimeta.model.UserRole;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.repository.KnowledgeQaCandidateRepository;
import com.shimeta.repository.KnowledgeQaJobRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QaExtractionServiceTest {

    private final KnowledgeBaseRepository kbs = mock(KnowledgeBaseRepository.class);
    private final KnowledgeDocumentRepository docs = mock(KnowledgeDocumentRepository.class);
    private final KnowledgeDocumentChunkRepository chunks = mock(KnowledgeDocumentChunkRepository.class);
    private final KnowledgeFaqRepository faqs = mock(KnowledgeFaqRepository.class);
    private final KnowledgeQaJobRepository jobs = mock(KnowledgeQaJobRepository.class);
    private final KnowledgeQaCandidateRepository cands = mock(KnowledgeQaCandidateRepository.class);
    private final ResourceAuthorizationService auth = mock(ResourceAuthorizationService.class);
    private final LlmGatewayService gateway = mock(LlmGatewayService.class);
    private final FaqImportService faqImport = mock(FaqImportService.class);
    private final CurrentActor dev = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
    private final Map<String, KnowledgeQaJob> savedJobs = new HashMap<>();
    private final List<KnowledgeQaCandidate> savedCands = new ArrayList<>();
    private QaExtractionService service;
    private KnowledgeDocument doc;

    record Unit(Integer getChunkIndex, String getParentChunkId, String getParentContent, String getContent,
                String getContextTitle) implements KnowledgeDocumentChunkRepository.UnitRow {}

    @BeforeEach
    void setUp() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb1");
        kb.setProvider("SPRING_AI");
        when(kbs.findById("kb1")).thenReturn(Optional.of(kb));
        doc = new KnowledgeDocument();
        doc.setId("d1");
        doc.setKnowledgeBaseId("kb1");
        doc.setExternalDocId("ext1");
        doc.setName("商场.pdf");
        when(docs.findById("d1")).thenReturn(Optional.of(doc));
        when(auth.canViewKnowledgeBase(any(), any())).thenReturn(true);
        when(auth.canManageKnowledgeBase(any(), any())).thenReturn(true);
        when(chunks.findUnitRowsByDocumentId("ext1")).thenReturn(List.of(
                new Unit(0, "p1", "【前檐】位置：A区L3；铺位号：L329；营业时间：10:00–21:30", "前檐 A区", "商场 › 书店"),
                new Unit(1, "p1", "【前檐】位置：A区L3；铺位号：L329；营业时间：10:00–21:30", "营业时间", "商场 › 书店"),
                new Unit(2, "p2", "停车首小时 15 元", "停车", "商场 › 停车")));
        when(faqs.findIdAndQuestionByKnowledgeBaseId("kb1")).thenReturn(List.<Object[]>of(new Object[]{"faq-9", "停车多少钱？"}));
        when(jobs.save(any())).thenAnswer(inv -> {
            KnowledgeQaJob j = inv.getArgument(0);
            if (j.getId() == null) j.setId("job1");
            savedJobs.put(j.getId(), j);
            return j;
        });
        when(jobs.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(savedJobs.get(inv.<String>getArgument(0))));
        when(cands.save(any())).thenAnswer(inv -> {
            KnowledgeQaCandidate c = inv.getArgument(0);
            savedCands.add(c);
            return c;
        });
        LlmProvider provider = new LlmProvider();
        provider.setId("prov");
        provider.setName("测试通道");
        when(gateway.resolveBackgroundRoute(any(), any())).thenReturn(new LlmGatewayService.BackgroundRoute(provider, "m1"));
        service = new QaExtractionService(kbs, docs, chunks, faqs, jobs, cands, auth, gateway, faqImport);
        service.dispatch = false;
    }

    @Test
    void parseToleratesWrappersAndAliases() {
        var items = QaExtractionService.parse("<think>x</think>```json\n[{\"question\":\"前檐在哪？\",\"answer\":\"A区L3\"},"
                + "{\"q\":\"几点关门\",\"a\":\"21:30\"},{\"question\":\"\",\"answer\":\"x\"}]\n```", 5);
        assertThat(items).extracting(QaExtractionService.ExtractedQa::question).containsExactly("前檐在哪？", "几点关门");
        assertThat(QaExtractionService.parse("[]", 5)).isEmpty();
        assertThat(QaExtractionService.parse("[{\"question\":\"a\",\"answer\":\"b\"},{\"question\":\"c\",\"answer\":\"d\"}]", 1)).hasSize(1);
        assertThatThrownBy(() -> QaExtractionService.parse("抱歉我不能", 5)).hasMessageContaining("JSON");
    }

    @Test
    void unitsUseEachParentOnce() {
        var units = service.units(doc);
        assertThat(units).hasSize(2);
        assertThat(units.get(0).text()).contains("L329");
        assertThat(units.get(1).title()).isEqualTo("商场 › 停车");
    }

    @Test
    void runExtractsDedupesAndFlagsExistingFaq() {
        when(gateway.completeOnce(any(), any(), any(), anyInt()))
                .thenReturn(new LlmGatewayService.Completion("[{\"question\":\"前檐在哪？\",\"answer\":\"A区L3 L329\"},"
                        + "{\"question\":\"前檐在哪?\",\"answer\":\"重复\"}]", 100, 50, "测试通道", "m1"))
                .thenReturn(new LlmGatewayService.Completion("[{\"question\":\"停车多少钱？\",\"answer\":\"首小时 15 元\"}]", 80, 30, "测试通道", "m1"));
        KnowledgeQaJob job = service.start("kb1", "d1", new QaExtractionService.StartRequest(null, null, 3), dev);
        service.run(job.getId());
        KnowledgeQaJob done = savedJobs.get(job.getId());
        assertThat(done.getStatus()).isEqualTo(KnowledgeQaJob.DONE);
        assertThat(done.getDoneUnits()).isEqualTo(2);
        assertThat(done.getExtracted()).isEqualTo(2);
        assertThat(done.getPromptTokens()).isEqualTo(180);
        assertThat(savedCands).hasSize(2);
        assertThat(savedCands.get(1).getDuplicateFaqId()).isEqualTo("faq-9");
    }

    @Test
    void approveWritesFaqAndValidates() {
        KnowledgeQaCandidate c = new KnowledgeQaCandidate();
        c.setId("c1");
        c.setKnowledgeBaseId("kb1");
        c.setQuestion("前檐在哪？");
        c.setAnswer("A区L3");
        c.setStatus(KnowledgeQaCandidate.PENDING);
        when(cands.findByKnowledgeBaseIdAndIdIn(eq("kb1"), any())).thenReturn(List.of(c));
        when(faqImport.upsertForApi(eq("kb1"), any(), eq("SKIP")))
                .thenReturn(new FaqImportService.ApiUpsertResult(FaqImportService.ACTION_CREATED, "faq-1", "INDEXED"));
        c.setImageUrls(QaExtractionService.imagesJson(List.of("/uploads/faq/a.png", "https://x.test/b.jpg", "/uploads/faq/a.png")));
        var captured = new java.util.concurrent.atomic.AtomicReference<com.shimeta.rag.dto.CreateFaqRequest>();
        when(faqImport.upsertForApi(eq("kb1"), any(), eq("SKIP"))).thenAnswer(inv -> {
            captured.set(inv.getArgument(1));
            return new FaqImportService.ApiUpsertResult(FaqImportService.ACTION_CREATED, "faq-1", "INDEXED");
        });
        var r = service.approve("kb1", List.of("c1"), null, null, dev);
        assertThat(r.get("created")).isEqualTo(1);
        assertThat(captured.get().getImageUrls()).containsExactly("/uploads/faq/a.png", "https://x.test/b.jpg");
        assertThatThrownBy(() -> QaExtractionService.imagesJson(List.of("file:///etc/passwd"))).hasMessageContaining("图片地址");
        assertThatThrownBy(() -> QaExtractionService.imagesJson(java.util.stream.IntStream.range(0, 10)
                .mapToObj(i -> "/uploads/" + i + ".png").toList())).hasMessageContaining("最多");
        assertThat(c.getStatus()).isEqualTo(KnowledgeQaCandidate.APPROVED);
        assertThat(c.getFaqId()).isEqualTo("faq-1");
        assertThatThrownBy(() -> service.approve("kb1", List.of(), null, null, dev)).hasMessageContaining("请选择");
        assertThatThrownBy(() -> service.approve("kb1", List.of("c1"), "ADD", null, dev)).hasMessageContaining("跳过或覆盖");
        assertThatThrownBy(() -> service.start("kb1", "d1", new QaExtractionService.StartRequest(null, null, 20), dev))
                .hasMessageContaining("1～10");
    }
}
