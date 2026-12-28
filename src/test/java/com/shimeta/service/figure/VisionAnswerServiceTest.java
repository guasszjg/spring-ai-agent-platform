package com.shimeta.service.figure;

import com.shimeta.model.Agent;
import com.shimeta.model.ChatAttachment;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.LlmProvider;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeFigureRepository;
import com.shimeta.service.LlmGatewayService;
import com.shimeta.storage.ObjectStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VisionAnswerServiceTest {

    private LlmGatewayService gateway;
    private KnowledgeBaseRepository kbRepository;
    private VisionAnswerService service;
    private KnowledgeBase kb;

    @BeforeEach
    void setUp() {
        gateway = mock(LlmGatewayService.class);
        kbRepository = mock(KnowledgeBaseRepository.class);
        service = new VisionAnswerService(gateway, mock(KnowledgeFigureRepository.class), kbRepository,
                mock(ObjectStorageService.class), 1568);
        kb = new KnowledgeBase();
        kb.setCloudImageRecognitionAllowed(false);
        when(kbRepository.findById("kb1")).thenReturn(Optional.of(kb));
    }

    private static Agent agent(boolean on, Integer limit) {
        Agent a = new Agent();
        a.setId("agent-1");
        a.setVisionAnswer(on);
        a.setVisionDailyLimit(limit);
        return a;
    }

    private static ChatAttachment figure() {
        return new ChatAttachment(ChatAttachment.KNOWLEDGE_FIGURE, "fig1", "kb1", "doc1", "手册.pdf", 3, "2.1 开机",
                "图 2-1 前面板", "MANUAL", "/u", "/t", 800, 600);
    }

    private void route(String baseUrl) {
        LlmProvider p = new LlmProvider();
        p.setName("看图通道");
        p.setBaseUrl(baseUrl);
        when(gateway.resolveVisionRoute()).thenReturn(Optional.of(new LlmGatewayService.VisionRoute(p, "vl", null, null)));
    }

    @Test
    void detectsQuestionsThatNeedTheImage() {
        assertTrue(VisionAnswerService.needsImage("电源键在哪"));
        assertTrue(VisionAnswerService.needsImage("指示灯是什么颜色"));
        assertTrue(VisionAnswerService.needsImage("发布要点哪个按钮"));
        assertTrue(VisionAnswerService.needsImage("图里左上角那个是什么"));
        assertFalse(VisionAnswerService.needsImage("广告机怎么开机"));
        assertFalse(VisionAnswerService.needsImage("支持哪些视频格式"));
        assertFalse(VisionAnswerService.needsImage(null));
    }

    @Test
    void offByDefaultAndSkipsWithoutFigureOrMatchingQuestion() {
        route("http://127.0.0.1:8002/v1");
        assertNull(service.decide(agent(false, null), "电源键在哪", List.of(figure())));
        assertEquals("这一轮没有检索到配图", service.decide(agent(true, null), "电源键在哪", List.of()).reason());
        assertFalse(service.decide(agent(true, null), "怎么开机", List.of(figure())).use());
        VisionAnswerService.Decision d = service.decide(agent(true, null), "电源键在哪", List.of(figure()));
        assertTrue(d.use(), d.reason());
        assertEquals("fig1", d.figure().figureId());
    }

    @Test
    void debugDraftOverridesPublishedSetting() {
        route("http://127.0.0.1:8002/v1");
        // 已发布是关，调试页草稿打开：本页调试会看图
        assertTrue(service.decide(agent(false, null), true, null, "电源键在哪", List.of(figure())).use());
        // 已发布是开，草稿关掉：不看图
        assertNull(service.decide(agent(true, null), false, null, "电源键在哪", List.of(figure())));
        // 草稿里的次数优先
        Agent a = agent(true, 100);
        service.addUsage(a.getId(), 3);
        assertFalse(service.decide(a, null, 3, "电源键在哪", List.of(figure())).use());
        assertEquals(3, VisionAnswerService.dailyLimit(a, 3));
    }

    @Test
    void respectsDailyLimit() {
        route("http://127.0.0.1:8002/v1");
        Agent a = agent(true, 2);
        service.addUsage(a.getId(), 2);
        VisionAnswerService.Decision d = service.decide(a, "电源键在哪", List.of(figure()));
        assertFalse(d.use());
        assertTrue(d.reason().contains("次数已满"), d.reason());
        assertEquals(VisionAnswerService.DEFAULT_DAILY_LIMIT, VisionAnswerService.dailyLimit(agent(true, null)));
    }

    @Test
    void cloudModelNeedsKnowledgeBaseConsent() {
        route("https://dashscope.aliyuncs.com/compatible-mode/v1");
        VisionAnswerService.Decision d = service.decide(agent(true, null), "电源键在哪", List.of(figure()));
        assertFalse(d.use());
        assertTrue(d.reason().contains("允许云端识图"), d.reason());
        kb.setCloudImageRecognitionAllowed(true);
        assertTrue(service.decide(agent(true, null), "电源键在哪", List.of(figure())).use());
    }

    @Test
    void noVisionModelConfigured() {
        when(gateway.resolveVisionRoute()).thenReturn(Optional.empty());
        assertFalse(service.decide(agent(true, null), "电源键在哪", List.of(figure())).use());
    }

    @Test
    void stripsThinking() {
        assertEquals("在右侧", VisionAnswerService.stripThink("<think>嗯</think>\n在右侧"));
    }
}
