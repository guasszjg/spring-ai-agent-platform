package com.shimeta.service.figure;

import com.shimeta.model.EmbeddingConfig;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.model.KnowledgeFigureVector;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeFigureRepository;
import com.shimeta.repository.KnowledgeFigureVectorRepository;
import com.shimeta.service.EmbeddingConfigService;
import com.shimeta.service.MultimodalEmbeddingClient;
import com.shimeta.storage.ObjectStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FigureVectorServiceTest {

    private EmbeddingConfigService configService;
    private MultimodalEmbeddingClient client;
    private KnowledgeFigureVectorRepository vectorRepository;
    private KnowledgeFigureRepository figureRepository;
    private KnowledgeBaseRepository kbRepository;
    private FigureVectorService service;
    private KnowledgeBase kb;
    private EmbeddingConfig cfg;

    @BeforeEach
    void setUp() {
        configService = mock(EmbeddingConfigService.class);
        client = mock(MultimodalEmbeddingClient.class);
        vectorRepository = mock(KnowledgeFigureVectorRepository.class);
        figureRepository = mock(KnowledgeFigureRepository.class);
        kbRepository = mock(KnowledgeBaseRepository.class);
        service = new FigureVectorService(configService, client, vectorRepository, figureRepository, kbRepository,
                mock(ObjectStorageService.class), mock(TransactionTemplate.class), 1024);
        kb = new KnowledgeBase();
        kb.setId("kb1");
        kb.setProvider("SPRING_AI");
        kb.setContentMode(KnowledgeBase.MODE_TEXT_IMAGE);
        kb.setFigureVectorSearch(true);
        kb.setCloudImageRecognitionAllowed(false);
        when(kbRepository.findById("kb1")).thenReturn(Optional.of(kb));
        cfg = new EmbeddingConfig();
        cfg.setName("本地多模态");
        cfg.setModelName("vl-emb");
        cfg.setBaseUrl("http://127.0.0.1:8002/v1");
        cfg.setRequestFormat("VLLM_CHAT");
        cfg.setImageInput(true);
        when(configService.getImageConfig()).thenReturn(Optional.of(cfg));
        when(configService.imageTarget(any())).thenReturn(new MultimodalEmbeddingClient.Target(cfg.getBaseUrl(), "", Map.of(),
                cfg.getModelName(), cfg.getRequestFormat()));
    }

    private KnowledgeFigureVector vec(String id, float... v) {
        return new KnowledgeFigureVector(id, "kb1", FigureVectorService.fingerprint(cfg), "sha-" + id,
                FigureVectorService.toBytes(MultimodalEmbeddingClient.normalize(v)), v.length);
    }

    @Test
    void textSearchKeepsHitsAboveThresholdSortedByScore() {
        when(vectorRepository.findByKnowledgeBaseIdAndModelFp(eq("kb1"), anyString()))
                .thenReturn(List.of(vec("a", 1, 0), vec("b", 0.6f, 0.8f), vec("c", 0, 1)));
        when(client.embedText(any(), eq("接线图"), anyBoolean(), any())).thenReturn(new float[]{1, 0});
        List<FigureVectorService.Hit> hits = service.searchText(List.of("kb1"), "接线图", 5);
        assertEquals(List.of("a", "b"), hits.stream().map(FigureVectorService.Hit::figureId).toList());
        assertEquals(1.0, hits.get(0).score(), 1e-4);
        // 门槛调高后只剩最像的
        kb.setFigureVectorThreshold(0.9);
        assertEquals(1, service.searchText(List.of("kb1"), "接线图", 5).size());
        // 不看门槛的试搜列出全部
        assertEquals(3, service.topText("kb1", "接线图", 5).size());
    }

    @Test
    void switchedOffOrCloudWithoutConsentFindsNothing() {
        when(vectorRepository.findByKnowledgeBaseIdAndModelFp(eq("kb1"), anyString())).thenReturn(List.of(vec("a", 1, 0)));
        when(client.embedText(any(), anyString(), anyBoolean(), any())).thenReturn(new float[]{1, 0});
        kb.setFigureVectorSearch(false);
        assertTrue(service.searchText(List.of("kb1"), "接线图", 5).isEmpty());
        kb.setFigureVectorSearch(true);
        cfg.setBaseUrl("https://dashscope.aliyuncs.com/compatible-mode/v1");
        cfg.setRequestFormat("DASHSCOPE_MM");
        FigureVectorService.ModelState m = service.model(kb);
        assertFalse(m.available());
        assertTrue(m.reason().contains("允许云端识图"), m.reason());
        assertTrue(service.searchText(List.of("kb1"), "接线图", 5).isEmpty());
        kb.setCloudImageRecognitionAllowed(true);
        assertTrue(service.model(kb).available());
    }

    @Test
    void noImageModel() {
        when(configService.getImageConfig()).thenReturn(Optional.empty());
        assertTrue(service.model(kb).reason().contains("图片向量模型"));
        assertEquals(0, service.vectorCount(kb));
    }

    @Test
    void todoSkipsDoneAndDisabledButRedoesChangedImages() {
        String fp = FigureVectorService.fingerprint(cfg);
        when(vectorRepository.findDone("kb1", fp)).thenReturn(List.of(new Object[]{"a", "sha-a"}, new Object[]{"b", "old"}));
        KnowledgeFigure a = figure("a", "sha-a", true);
        KnowledgeFigure b = figure("b", "sha-b", true);
        KnowledgeFigure c = figure("c", "sha-c", true);
        KnowledgeFigure d = figure("d", "sha-d", false);
        when(figureRepository.findByKnowledgeBaseId("kb1")).thenReturn(List.of(a, b, c, d));
        assertEquals(List.of("b", "c"), service.todo(kb, fp).stream().map(KnowledgeFigure::getId).toList());
    }

    @Test
    void fingerprintChangesWithModel() {
        String before = FigureVectorService.fingerprint(cfg);
        cfg.setModelName("other");
        assertFalse(before.equals(FigureVectorService.fingerprint(cfg)));
    }

    private static KnowledgeFigure figure(String id, String sha, boolean enabled) {
        KnowledgeFigure f = new KnowledgeFigure();
        f.setId(id);
        f.setSha256(sha);
        f.setEnabled(enabled);
        f.setObjectKey("k/" + id);
        f.setKnowledgeBaseId("kb1");
        return f;
    }
}
