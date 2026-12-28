package com.shimeta.controller;

import com.shimeta.config.PublicUrlResolver;
import com.shimeta.model.*;
import com.shimeta.rag.RetrievedChunk;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.security.*;
import com.shimeta.service.*;
import com.shimeta.service.figure.KnowledgeFigureService;
import com.shimeta.service.figure.KnowledgeImageItemService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 开放接口：检索带图、图片库 */
class OpenKnowledgeBaseFigureTest {

    private final KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
    private final KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
    private final ResourceAuthorizationService auth = mock(ResourceAuthorizationService.class);
    private final KnowledgeFigureService figureService = mock(KnowledgeFigureService.class);
    private final KnowledgeImageItemService imageService = mock(KnowledgeImageItemService.class);
    private OpenKnowledgeBaseController controller;
    private final OpenApiKey key = new OpenApiKey();
    private final AppUser owner = new AppUser();
    private final KnowledgeBase kb = new KnowledgeBase();

    @BeforeEach
    void setUp() {
        controller = new OpenKnowledgeBaseController(kbService, kbRepo, auth, mock(AuditRecorder.class),
                mock(UsageRecorder.class), mock(FaqImportService.class));
        controller.setFigureServices(figureService, imageService, new PublicUrlResolver("https://ai.example.com"));
        owner.setId("u1");
        owner.setUsername("dev");
        owner.setRole(UserRole.DEVELOPER.getCode());
        owner.setStatus(UserStatus.ACTIVE);
        key.setId("oak-1");
        key.setOwnerId("u1");
        key.setStatus("ACTIVE");
        key.setAgentScope(List.of());
        kb.setId("kb-1");
        kb.setContentMode(KnowledgeBase.MODE_TEXT_IMAGE);
        when(kbRepo.findById("kb-1")).thenReturn(Optional.of(kb));
        when(auth.canUseKnowledgeBase(any(), eq(kb))).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        OpenApiContext.clear();
    }

    private void scopes(String... s) {
        key.setScopes(List.of(s));
        OpenApiContext.set(new OpenApiContext("req-1", key, owner, "127.0.0.1"));
    }

    @SuppressWarnings("unchecked")
    private static Object data(ResponseEntity<?> r) {
        return ((ApiResponse<Object>) r.getBody()).getData();
    }

    private static ChatAttachment att() {
        return new ChatAttachment(ChatAttachment.KNOWLEDGE_FIGURE, "fig-1", "kb-1", "doc-1", "手册.pdf", 18, "节目发布",
                "图 3-2", "POSITION", "/figures/fig-1?exp=1&k=oak-1&sig=x", "/figures/fig-1/thumb?exp=1&k=oak-1&sig=y", 800, 600);
    }

    @Test
    void retrieveKeepsArrayWithoutFlagAndAddsFiguresWithFlag() {
        scopes(OpenApiScopes.KB_READ);
        RetrievedChunk c = RetrievedChunk.builder().chunkId("c1").content("x").score(0.9).build();
        when(kbService.retrieveChunks(eq("kb-1"), eq("发布节目"), anyInt())).thenReturn(List.of(c));
        // 不带 with_figures：和以前一样是切片数组
        assertThat(data(controller.retrieve("kb-1", Map.of("query", "发布节目"), new MockHttpServletRequest()))).isInstanceOf(List.class);

        when(figureService.finalSelection(eq("kb-1"), any(), eq("发布节目"), any()))
                .thenReturn(new KnowledgeFigureService.FigureSelection(List.of(att()), Map.of()));
        when(figureService.figuresForChunks(eq("kb-1"), any(), eq("发布节目"), any())).thenReturn(Map.of("c1", List.of(att())));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", "发布节目");
        body.put("with_figures", true);
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) data(controller.retrieve("kb-1", body, new MockHttpServletRequest()));
        assertThat(d).containsKeys("chunks", "attachments", "chunk_attachments");
        @SuppressWarnings("unchecked")
        Map<String, Object> first = ((List<Map<String, Object>>) d.get("attachments")).get(0);
        assertThat(first.get("figure_id")).isEqualTo("fig-1");
        assertThat(first.get("page_number")).isEqualTo(18);
        assertThat((String) first.get("url")).startsWith("https://ai.example.com/figures/fig-1");
        assertThat(((Map<?, ?>) d.get("chunk_attachments")).containsKey("c1")).isTrue();
    }

    @Test
    void imageItemsNeedScopes() {
        scopes(OpenApiScopes.KB_READ);
        // 只有 kb:read 不能上传、改、删
        assertThat(controller.deleteImageItem("kb-1", "fig-1").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        Map<String, Object> list = new LinkedHashMap<>();
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("url", "/figures/fig-1?sig=a");
        item.put("thumbnailUrl", "/figures/fig-1/thumb?sig=b");
        list.put("items", List.of(item));
        when(imageService.list(eq("kb-1"), any(), any(), eq(1), eq(24), any())).thenReturn(list);
        ResponseEntity<?> r = controller.listImageItems("kb-1", null, null, 1, 24, new MockHttpServletRequest());
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(item.get("url")).isEqualTo("https://ai.example.com/figures/fig-1?sig=a");
    }

    @Test
    void imageItemErrorsMapToStatus() {
        scopes(OpenApiScopes.KB_WRITE);
        when(imageService.delete(eq("kb-1"), eq(List.of("nope")), any())).thenThrow(new IllegalArgumentException("图片不存在"));
        assertThat(controller.deleteImageItem("kb-1", "nope").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        when(imageService.delete(eq("kb-1"), eq(List.of("x")), any())).thenThrow(new IllegalStateException("权限不足：您无权管理该知识库"));
        assertThat(controller.deleteImageItem("kb-1", "x").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
