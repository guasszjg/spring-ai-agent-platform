package com.shimeta.service.figure;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.rag.RetrievedChunk;
import com.shimeta.rag.pipeline.ChunkDedup;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeFigureRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.KnowledgeBaseService;
import com.shimeta.service.ResourceAuthorizationService;
import com.shimeta.storage.ObjectStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** M2b 图片库服务：上传校验和去重、删除先校验再删、检索去重不并掉不同的图 */
class KnowledgeImageItemServiceTest {

    private KnowledgeBaseRepository kbRepository;
    private KnowledgeDocumentRepository documentRepository;
    private KnowledgeFigureRepository figureRepository;
    private ObjectStorageService storage;
    private ResourceAuthorizationService authorization;
    private FigureRecognizers recognizers;
    private FigureRecognitionQueue queue;
    private FigureDerivedChunks derived;
    private KnowledgeBaseService kbService;
    private KnowledgeImageItemService service;
    private KnowledgeBase kb;
    private final CurrentActor actor = mock(CurrentActor.class);

    @BeforeEach
    void setUp() {
        kbRepository = mock(KnowledgeBaseRepository.class);
        documentRepository = mock(KnowledgeDocumentRepository.class);
        figureRepository = mock(KnowledgeFigureRepository.class);
        storage = mock(ObjectStorageService.class);
        authorization = mock(ResourceAuthorizationService.class);
        recognizers = mock(FigureRecognizers.class);
        queue = mock(FigureRecognitionQueue.class);
        derived = mock(FigureDerivedChunks.class);
        kbService = mock(KnowledgeBaseService.class);
        TransactionTemplate tx = new TransactionTemplate(mock(PlatformTransactionManager.class));
        service = new KnowledgeImageItemService(kbRepository, documentRepository, figureRepository, storage, authorization,
                recognizers, queue, derived, mock(FigureUrlSigner.class), kbService, tx,
                mock(KnowledgeDocumentChunkRepository.class));

        kb = new KnowledgeBase();
        kb.setId("kb1");
        kb.setProvider("SPRING_AI");
        kb.setContentMode(KnowledgeBase.MODE_TEXT_IMAGE);
        when(kbRepository.findById("kb1")).thenReturn(Optional.of(kb));
        when(authorization.canManageKnowledgeBase(actor, kb)).thenReturn(true);
        when(recognizers.plan(kb)).thenReturn(new FigureRecognizers.Plan(List.of(), "未配置"));
        when(documentRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        when(figureRepository.save(any())).thenAnswer(i -> i.getArgument(0));
        when(derived.sync(any(), any(), any())).thenReturn(true);
    }

    private static byte[] png(int w, int h, int rgb) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, 0, rgb);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static MultipartFile file(String name, byte[] data) {
        return new MockMultipartFile("files", name, "image/png", data);
    }

    @Test
    @SuppressWarnings("unchecked")
    void uploadRejectsBadFilesAndDuplicatesButKeepsTheRest() throws Exception {
        byte[] a = png(120, 80, 0x112233);
        List<MultipartFile> files = List.of(
                file("a.png", a),
                file("dup.png", a),
                file("tiny.png", png(10, 10, 0)),
                file("doc.pdf", new byte[]{1, 2, 3}),
                file("b.png", png(130, 90, 0x445566)));
        Map<String, Object> out = service.upload("kb1", files, new ArrayList<>(List.of("接口面板", "", "", "")), actor);

        List<Map<String, Object>> created = (List<Map<String, Object>>) out.get("created");
        List<Map<String, Object>> rejected = (List<Map<String, Object>>) out.get("rejected");
        assertEquals(List.of("a.png", "b.png"), created.stream().map(m -> m.get("name")).toList());
        assertEquals(List.of("dup.png", "tiny.png", "doc.pdf"), rejected.stream().map(m -> m.get("name")).toList());
        assertEquals(0, out.get("recognizing"), "没有识别方式时不排队");
        verify(storage, times(4)).putObject(anyString(), any(), anyLong(), anyString()); // 两张图各存原图和缩略图
        verify(derived, times(2)).sync(any(), any(), any());
    }

    @Test
    void uploadNeedsTextImageMode() {
        kb.setContentMode(null);
        assertThrows(IllegalArgumentException.class,
                () -> service.upload("kb1", List.of(file("a.png", new byte[]{1})), null, actor));
    }

    @Test
    void deleteChecksEveryIdBeforeDeletingAnything() {
        KnowledgeFigure ok = new KnowledgeFigure();
        ok.setId("fig-ok");
        ok.setKnowledgeBaseId("kb1");
        ok.setSource(KnowledgeFigure.SOURCE_UPLOAD);
        ok.setDocumentId("doc-ok");
        when(figureRepository.findById("fig-ok")).thenReturn(Optional.of(ok));
        when(figureRepository.findById("fig-missing")).thenReturn(Optional.empty());

        assertThrows(IllegalArgumentException.class, () -> service.delete("kb1", List.of("fig-ok", "fig-missing"), actor));
        verify(kbService, never()).deleteDocument(anyString(), anyString(), any());

        assertEquals(1, service.delete("kb1", List.of("fig-ok", "fig-ok"), actor).get("deleted"));
        verify(kbService).deleteDocument(eq("kb1"), eq("doc-ok"), eq(actor));
    }

    @Test
    void documentFiguresCannotBeManagedAsImageItems() {
        KnowledgeFigure docFigure = new KnowledgeFigure();
        docFigure.setId("fig-doc");
        docFigure.setKnowledgeBaseId("kb1");
        when(figureRepository.findById("fig-doc")).thenReturn(Optional.of(docFigure));
        assertThrows(IllegalArgumentException.class, () -> service.delete("kb1", List.of("fig-doc"), actor));
    }

    @Test
    void imageItemCountsFollowIndexResult() {
        KnowledgeDocument d = new KnowledgeDocument();
        KnowledgeFigure f = new KnowledgeFigure();
        FigureDerivedChunks.updateImageItemCounts(d, f, true);
        assertEquals(1L, d.getChunkCount());
        assertEquals(1L, d.getEnabledChunkCount());
        f.setEnabled(false);
        FigureDerivedChunks.updateImageItemCounts(d, f, true);
        assertEquals(0L, d.getEnabledChunkCount());
        FigureDerivedChunks.updateImageItemCounts(d, f, false);
        assertEquals(0L, d.getChunkCount());
    }

    @Test
    void dedupKeepsTwoImageItemsWithTheSameCaption() {
        RetrievedChunk a = chunk("c1", "接口面板", Map.of("imageItem", true, "figureId", "f1"));
        RetrievedChunk b = chunk("c2", "接口面板", Map.of("imageItem", true, "figureId", "f2"));
        RetrievedChunk c = chunk("c3", "接口面板", Map.of());
        RetrievedChunk d = chunk("c4", "接口 面板", Map.of());
        List<RetrievedChunk> out = ChunkDedup.distinctByContent(List.of(a, b, c, d));
        assertEquals(List.of("c1", "c2", "c3"), out.stream().map(RetrievedChunk::chunkId).toList());
        assertTrue(KnowledgeFigure.isImageItemDoc("img-123"));
    }

    private static RetrievedChunk chunk(String id, String content, Map<String, Object> meta) {
        return RetrievedChunk.builder().chunkId(id).content(content).metadata(meta).build();
    }
}
