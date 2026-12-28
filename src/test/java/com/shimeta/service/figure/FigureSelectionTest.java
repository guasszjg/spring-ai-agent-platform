package com.shimeta.service.figure;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeChunkFigure;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.rag.RetrievedChunk;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeChunkFigureRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeFigureRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 回答选图：带了哪几张、其余的为什么没带 */
class FigureSelectionTest {

    private final KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
    private final KnowledgeDocumentRepository docRepo = mock(KnowledgeDocumentRepository.class);
    private final KnowledgeFigureRepository figRepo = mock(KnowledgeFigureRepository.class);
    private final KnowledgeChunkFigureRepository linkRepo = mock(KnowledgeChunkFigureRepository.class);
    private final KnowledgeDocumentChunkRepository chunkRepo = mock(KnowledgeDocumentChunkRepository.class);
    private KnowledgeFigureService service;
    private final List<KnowledgeFigure> figures = new ArrayList<>();
    private final List<KnowledgeChunkFigure> links = new ArrayList<>();

    @BeforeEach
    void setUp() {
        service = new KnowledgeFigureService(kbRepo, docRepo, figRepo, linkRepo, null, chunkRepo, null, null, null, null, null, null,
                mock(FigureUrlSigner.class));
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb");
        kb.setContentMode(KnowledgeBase.MODE_TEXT_IMAGE);
        when(kbRepo.findById("kb")).thenReturn(Optional.of(kb));
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setId("doc");
        doc.setName("手册.pdf");
        when(docRepo.findById("doc")).thenReturn(Optional.of(doc));
        when(figRepo.findByIdIn(anyCollection())).thenAnswer(inv -> figures);
        when(linkRepo.findByChunkIdIn(anyCollection())).thenAnswer(inv -> links);
        when(figRepo.findByDocumentIdOrderByFigureNoAsc(anyString())).thenReturn(List.of());
        when(figRepo.fingerprintByDocument(any())).thenReturn(List.of());
    }

    private KnowledgeFigure fig(String id, String sha, int page, String text, boolean enabled) {
        KnowledgeFigure f = new KnowledgeFigure();
        f.setId(id);
        f.setKnowledgeBaseId("kb");
        f.setDocumentId("doc");
        f.setSha256(sha);
        f.setPageIndex(page);
        f.setRecognizedText(text);
        f.setRecognitionStatus(KnowledgeFigure.REC_TEXT);
        f.setEnabled(enabled);
        figures.add(f);
        return f;
    }

    private void link(String chunkId, String figureId) {
        links.add(new KnowledgeChunkFigure(chunkId, figureId, KnowledgeChunkFigure.POSITION, 1.0));
    }

    private static RetrievedChunk chunk(String id, double score) {
        return RetrievedChunk.builder().chunkId(id).documentId("ext").content("x").score(score).build();
    }

    @Test
    void reportsWhyFiguresWereLeftOut() {
        fig("f1", "s1", 3, "节目发布 选择设备 下发", true);
        fig("f2", "s1", 49, "节目发布 选择设备 下发", true);   // 同一张图的另一处
        fig("f3", "s3", 4, "节目发布 停用的图", false);
        fig("f4", "s4", 5, "系统日志 操作记录", true);          // 和问题没有相同实词
        link("c1", "f1");
        link("c1", "f3");
        link("c2", "f2");
        link("c2", "f4");
        var sel = service.selectFigures(List.of(chunk("c1", 0.9), chunk("c2", 0.8), chunk("c9", 0.3)), Map.of(), 3, "怎么发布节目");
        // 同一张图只带排名靠前的那一处（第 4 页）
        assertEquals(List.of("f1"), sel.attachments().stream().map(a -> a.figureId()).toList());
        assertEquals(4, sel.attachments().get(0).pageNumber());
        Map<String, Object> r = sel.report();
        assertEquals(2, r.get("chunks"));
        assertEquals(1, r.get("droppedChunks"));
        assertEquals(2, r.get("linkedChunks"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> skipped = (List<Map<String, Object>>) r.get("skipped");
        Map<String, Object> reasons = new java.util.HashMap<>();
        skipped.forEach(m -> reasons.put((String) m.get("figureId"), m.get("reason")));
        assertEquals(Map.of("f3", "DISABLED", "f2", "SAME_IMAGE", "f4", "NOT_RELEVANT"), reasons);
    }

    @Test
    void manualLinkIsKeptEvenWhenFigureTextDiffers() {
        // 截图里只有天气元素的字，和「节目编辑器」没有相同的词；人工关联的照样带
        fig("f1", "s1", 9, "雨水 1℃ 湿度 北京市", true);
        links.add(new KnowledgeChunkFigure("c1", "f1", KnowledgeChunkFigure.MANUAL, 1.0));
        var sel = service.selectFigures(List.of(chunk("c1", 0.9)), Map.of(), 3, "介绍下节目编辑器");
        assertEquals(List.of("f1"), sel.attachments().stream().map(a -> a.figureId()).toList());
        // 按位置自动关联的仍要求相关
        links.clear();
        links.add(new KnowledgeChunkFigure("c1", "f1", KnowledgeChunkFigure.POSITION, 1.0));
        assertEquals("ALL_FILTERED", service.selectFigures(List.of(chunk("c1", 0.9)), Map.of(), 3, "介绍下节目编辑器").report().get("result"));
    }

    @Test
    void tellsNoLinksFromNoChunks() {
        assertEquals("NO_CHUNKS", service.selectFigures(List.of(), Map.of(), 3, "发布").report().get("result"));
        assertEquals("NO_LINKS", service.selectFigures(List.of(chunk("c1", 0.9)), Map.of(), 3, "发布").report().get("result"));
        fig("f4", "s4", 5, "系统日志 操作记录", true);
        link("c1", "f4");
        assertEquals("ALL_FILTERED", service.selectFigures(List.of(chunk("c1", 0.9)), Map.of(), 3, "发布节目").report().get("result"));
    }
}
