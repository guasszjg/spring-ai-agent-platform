package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeDocumentChunk;
import com.shimeta.rag.SpringAiKnowledgeBaseProvider;
import com.shimeta.rag.parser.DocumentParsingService;
import com.shimeta.rag.pipeline.ChunkSettings;
import com.shimeta.rag.pipeline.ContextBudgetPruner;
import com.shimeta.rag.pipeline.DocumentChunker;
import com.shimeta.rag.pipeline.KeywordRetriever;
import com.shimeta.rag.pipeline.LocalEmbeddingService;
import com.shimeta.rag.pipeline.QueryTransformer;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.figure.KnowledgeFigureService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DocumentIndexingServiceTest {

    private KnowledgeBaseRepository kbRepository;
    private KnowledgeDocumentRepository docRepository;
    private SpringAiKnowledgeBaseProvider springAiProvider;
    private ApplicationEventPublisher eventPublisher;
    private QaExtractionService qaExtractionService;
    private DocumentIndexingService service;

    @BeforeEach
    void setUp() {
        kbRepository = mock(KnowledgeBaseRepository.class);
        docRepository = mock(KnowledgeDocumentRepository.class);
        springAiProvider = mock(SpringAiKnowledgeBaseProvider.class);
        eventPublisher = mock(ApplicationEventPublisher.class);
        qaExtractionService = mock(QaExtractionService.class);

        service = new DocumentIndexingService(kbRepository, docRepository, springAiProvider);
        service.setExecutor(Runnable::run);
        service.setEventPublisher(eventPublisher);
        service.setQaExtractionService(qaExtractionService);
    }

    @Test
    void computePercentCoversNormalAndPdfOcrStages() {
        // 普通文档：排队 0 → 解析 5 → 切片 10 → 向量化 10~95 → 写入 97 → 完成 100
        assertEquals(0, DocumentIndexingService.computePercent("QUEUED", 0, 0, false));
        assertEquals(5, DocumentIndexingService.computePercent("PARSING", 0, 0, false));
        assertEquals(10, DocumentIndexingService.computePercent("CHUNKING", 0, 0, false));
        assertEquals(10, DocumentIndexingService.computePercent("EMBEDDING", 0, 100, false));
        assertEquals(53, DocumentIndexingService.computePercent("EMBEDDING", 50, 100, false));
        assertEquals(95, DocumentIndexingService.computePercent("EMBEDDING", 100, 100, false));
        assertEquals(97, DocumentIndexingService.computePercent("SAVING", 100, 100, false));
        assertEquals(100, DocumentIndexingService.computePercent("COMPLETED", 100, 100, false));

        // PDF 强制 OCR：排队 0 → OCR 5~50 → 切片 52 → 向量化 52~95 → 写入 97 → 完成 100
        assertEquals(5, DocumentIndexingService.computePercent("OCR", 0, 10, true));
        assertEquals(28, DocumentIndexingService.computePercent("OCR", 5, 10, true));
        assertEquals(50, DocumentIndexingService.computePercent("OCR", 10, 10, true));
        assertEquals(52, DocumentIndexingService.computePercent("CHUNKING", 0, 0, true));
        assertEquals(74, DocumentIndexingService.computePercent("EMBEDDING", 5, 10, true));
        assertEquals(95, DocumentIndexingService.computePercent("EMBEDDING", 10, 10, true));
    }

    @Test
    void submitProcessesDocumentUpdatesStatusCostAndTriggersPostTasks() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb-1");
        kb.setProvider("SPRING_AI");
        kb.setEmbeddingTokens(100L);
        kb.setRerankTokens(0L);

        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setId("doc-1");
        doc.setKnowledgeBaseId("kb-1");
        doc.setExternalDocId("ext-1");
        doc.setName("manual.pdf");
        doc.setIndexingStatus("waiting");

        when(docRepository.findById("doc-1")).thenReturn(Optional.of(doc));
        when(docRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(kbRepository.findById("kb-1")).thenReturn(Optional.of(kb));
        when(kbRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        List<Integer> observedPercents = new ArrayList<>();
        when(springAiProvider.indexDocumentBytes(eq("ds-1"), eq("ext-1"), eq("manual.pdf"),
                any(), isNull(), any(), any())).thenAnswer(inv -> {
            SpringAiKnowledgeBaseProvider.IndexProgressListener listener = inv.getArgument(5);
            listener.onStage("PARSING", 0, 0);
            observedPercents.add(service.getProgress("doc-1").orElseThrow().percent());
            listener.onStage("EMBEDDING", 5, 10);
            observedPercents.add(service.getProgress("doc-1").orElseThrow().percent());
            listener.onStage("SAVING", 10, 10);
            observedPercents.add(service.getProgress("doc-1").orElseThrow().percent());
            return new SpringAiKnowledgeBaseProvider.IndexedDocumentResult(
                    "ext-1", "manual.pdf", 2500L, 1200L, 10, "PDF", "PDF_TEXT_PARSER", false);
        });

        CurrentActor actor = mock(CurrentActor.class);
        DocumentIndexingService.IndexingJob job = new DocumentIndexingService.IndexingJob(
                "doc-1", "kb-1", "ds-1", "ext-1", "manual.pdf",
                "hello".getBytes(StandardCharsets.UTF_8), null, true, true, actor);

        service.submit(job);

        assertEquals(List.of(5, 53, 97), observedPercents);
        assertEquals("completed", doc.getIndexingStatus());
        assertEquals(2500L, doc.getWordCount());
        assertEquals(1200L, doc.getTokenCount());
        assertEquals("PDF_TEXT_PARSER", doc.getParserType());
        assertNull(doc.getErrorMessage());
        assertEquals(1300L, kb.getEmbeddingTokens());

        DocumentIndexingService.ProgressSnapshot finalSnap = service.getProgress("doc-1").orElseThrow();
        assertEquals("COMPLETED", finalSnap.stage());
        assertEquals(100, finalSnap.percent());
        assertEquals(10, finalSnap.done());
        assertEquals(10, finalSnap.total());

        verify(eventPublisher).publishEvent(new KnowledgeFigureService.DocumentUploadedEvent("kb-1", "doc-1"));
        verify(qaExtractionService).start("kb-1", "doc-1", null, actor);
    }

    @Test
    void failureMarksDocumentErrorAndRecordsFailedSnapshot() {
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setId("doc-err");
        doc.setKnowledgeBaseId("kb-1");
        doc.setExternalDocId("ext-err");
        doc.setName("broken.pdf");
        doc.setIndexingStatus("waiting");

        when(docRepository.findById("doc-err")).thenReturn(Optional.of(doc));
        when(docRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(springAiProvider.indexDocumentBytes(anyString(), anyString(), anyString(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("Embedding 服务不可用"));

        DocumentIndexingService.IndexingJob job = new DocumentIndexingService.IndexingJob(
                "doc-err", "kb-1", "ds-1", "ext-err", "broken.pdf",
                "bad".getBytes(StandardCharsets.UTF_8), null, false, false, null);

        service.submit(job);

        assertEquals("error", doc.getIndexingStatus());
        assertEquals("Embedding 服务不可用", doc.getErrorMessage());
        DocumentIndexingService.ProgressSnapshot snap = service.getProgress("doc-err").orElseThrow();
        assertEquals("FAILED", snap.stage());
        assertEquals("Embedding 服务不可用", snap.error());
    }

    @Test
    void cancelDuringIndexingDeletesOrphanChunksAndClearsProgress() {
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setId("doc-del");
        doc.setKnowledgeBaseId("kb-1");
        doc.setExternalDocId("ext-del");
        doc.setName("deleting.pdf");
        doc.setIndexingStatus("waiting");

        when(docRepository.findById("doc-del")).thenReturn(Optional.of(doc));
        when(docRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(springAiProvider.indexDocumentBytes(anyString(), anyString(), anyString(), any(), any(), any(), any()))
                .thenAnswer(inv -> {
                    service.cancelAndClear("doc-del");
                    throw new CancellationException("已取消");
                });

        DocumentIndexingService.IndexingJob job = new DocumentIndexingService.IndexingJob(
                "doc-del", "kb-1", "ds-1", "ext-del", "deleting.pdf",
                "abc".getBytes(StandardCharsets.UTF_8), null, false, false, null);

        service.submit(job);

        verify(springAiProvider).deleteDocument("ds-1", "ext-del");
        assertTrue(service.getProgress("doc-del").isEmpty());
    }

    @Test
    void failInterruptedDocumentsOnlyAffectsSpringAiKnowledgeBases() {
        KnowledgeDocument springDoc = new KnowledgeDocument();
        springDoc.setId("doc-s");
        springDoc.setKnowledgeBaseId("kb-spring");
        springDoc.setIndexingStatus("indexing");

        KnowledgeDocument difyDoc = new KnowledgeDocument();
        difyDoc.setId("doc-d");
        difyDoc.setKnowledgeBaseId("kb-dify");
        difyDoc.setIndexingStatus("waiting");

        KnowledgeBase springKb = new KnowledgeBase();
        springKb.setId("kb-spring");
        springKb.setProvider("SPRING_AI");

        KnowledgeBase difyKb = new KnowledgeBase();
        difyKb.setId("kb-dify");
        difyKb.setProvider("DIFY");

        when(docRepository.findByIndexingStatusIn(List.of("waiting", "indexing")))
                .thenReturn(List.of(springDoc, difyDoc));
        when(kbRepository.findById("kb-spring")).thenReturn(Optional.of(springKb));
        when(kbRepository.findById("kb-dify")).thenReturn(Optional.of(difyKb));

        service.failInterruptedDocuments();

        assertEquals("error", springDoc.getIndexingStatus());
        assertTrue(springDoc.getErrorMessage().contains("服务重启"));
        verify(docRepository).save(springDoc);

        assertEquals("waiting", difyDoc.getIndexingStatus());
        verify(docRepository, never()).save(difyDoc);
    }

    @Test
    void fillProgressPopulatesOnlyInFlightDocuments() {
        DocumentIndexingService.IndexingJob job = new DocumentIndexingService.IndexingJob(
                "doc-1", "kb-1", "ds-1", "ext-1", "a.txt",
                new byte[0], null, false, false, null);
        service.registerQueued(job);

        KnowledgeDocument waitingDoc = new KnowledgeDocument();
        waitingDoc.setId("doc-1");
        waitingDoc.setIndexingStatus("waiting");

        KnowledgeDocument doneDoc = new KnowledgeDocument();
        doneDoc.setId("doc-1");
        doneDoc.setIndexingStatus("completed");

        service.fillProgress(List.of(waitingDoc, doneDoc));

        assertEquals(0, waitingDoc.getIndexingPercent());
        assertEquals("QUEUED", waitingDoc.getIndexingStage());
        assertEquals("排队中", waitingDoc.getIndexingStageLabel());
        assertNull(doneDoc.getIndexingPercent());
    }

    @Test
    void providerIndexDocumentBytesReportsStagesAndSupportsCancellation() {
        KnowledgeDocumentChunkRepository chunkRepo = mock(KnowledgeDocumentChunkRepository.class);
        KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
        DocumentChunker chunker = new DocumentChunker();
        LocalEmbeddingService embeddingService = mock(LocalEmbeddingService.class);
        DocumentParsingService parsingService = mock(DocumentParsingService.class);

        when(embeddingService.embed(anyString())).thenReturn(new float[]{0.1f, 0.2f});
        String text = "A".repeat(400) + "\n\n" + "B".repeat(400) + "\n\n" + "C".repeat(400);
        when(parsingService.parse(any(), eq("demo.txt"), eq(false), any()))
                .thenReturn(DocumentParsingService.ParseResult.ofText(text, "TXT", "DIRECT_TEXT", Map.of()));
        doAnswer(inv -> inv.getArgument(0)).when(chunkRepo).saveAll(any());

        SpringAiKnowledgeBaseProvider provider = new SpringAiKnowledgeBaseProvider(
                chunkRepo, kbRepo, chunker, embeddingService,
                mock(KeywordRetriever.class), mock(QueryTransformer.class), mock(ContextBudgetPruner.class),
                parsingService, null, null, null, null);

        List<String> stages = new ArrayList<>();
        List<int[]> embedSteps = new ArrayList<>();
        SpringAiKnowledgeBaseProvider.IndexedDocumentResult res = provider.indexDocumentBytes(
                "kb-1", "ext-1", "demo.txt", text.getBytes(StandardCharsets.UTF_8),
                new ChunkSettings(ChunkSettings.FLAT, 100, 300, 0, 1200, 150, false),
                (stage, done, total) -> {
                    stages.add(stage);
                    if ("EMBEDDING".equals(stage)) {
                        embedSteps.add(new int[]{done, total});
                    }
                },
                () -> false
        );

        assertTrue(res.chunkCount() >= 3);
        assertEquals("PARSING", stages.get(0));
        assertTrue(stages.contains("CHUNKING"));
        assertTrue(stages.contains("EMBEDDING"));
        assertEquals("SAVING", stages.get(stages.size() - 1));
        assertEquals(0, embedSteps.get(0)[0]);
        assertEquals(res.chunkCount(), embedSteps.get(embedSteps.size() - 1)[0]);
        assertEquals(res.chunkCount(), embedSteps.get(embedSteps.size() - 1)[1]);

        // 验证取消检查在中途立即生效
        AtomicBoolean cancelled = new AtomicBoolean(true);
        assertThrows(CancellationException.class, () -> provider.indexDocumentBytes(
                "kb-1", "ext-2", "demo.txt", text.getBytes(StandardCharsets.UTF_8),
                null, null, cancelled::get));
    }
}
