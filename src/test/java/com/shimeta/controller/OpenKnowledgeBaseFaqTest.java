package com.shimeta.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.*;
import com.shimeta.rag.dto.CreateFaqRequest;
import com.shimeta.rag.dto.UpdateFaqRequest;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.security.*;
import com.shimeta.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OpenKnowledgeBaseFaqTest {

    @Mock
    private KnowledgeBaseService knowledgeBaseService;
    @Mock
    private KnowledgeBaseRepository knowledgeBaseRepository;
    @Mock
    private ResourceAuthorizationService authorizationService;
    @Mock
    private AuditRecorder auditRecorder;
    @Mock
    private UsageRecorder usageRecorder;
    @Mock
    private FaqImportService faqImportService;

    private OpenKnowledgeBaseController controller;
    private OpenApiKey key;
    private AppUser owner;
    private KnowledgeBase kb;

    @BeforeEach
    void setUp() {
        controller = new OpenKnowledgeBaseController(knowledgeBaseService, knowledgeBaseRepository,
                authorizationService, auditRecorder, usageRecorder, faqImportService);
        owner = new AppUser();
        owner.setId("usr-dev-1");
        owner.setUsername("developer1");
        owner.setRole(UserRole.DEVELOPER.getCode());
        owner.setStatus(UserStatus.ACTIVE);
        key = new OpenApiKey();
        key.setId("oak-1");
        key.setName("Test Key");
        key.setOwnerId(owner.getId());
        key.setStatus("ACTIVE");
        kb = new KnowledgeBase();
        kb.setId("kb-1");
        kb.setName("测试库");
    }

    @AfterEach
    void tearDown() {
        OpenApiContext.clear();
        CurrentActor.clear();
    }

    private void context(String... scopes) {
        key.setScopes(List.of(scopes));
        key.setAgentScope(List.of());
        OpenApiContext ctx = new OpenApiContext("req-1", key, owner, "127.0.0.1");
        OpenApiContext.set(ctx);
        CurrentActor.set(ctx.asActor());
    }

    private void manageable() {
        when(knowledgeBaseRepository.findById("kb-1")).thenReturn(Optional.of(kb));
        when(authorizationService.canManageKnowledgeBase(any(), eq(kb))).thenReturn(true);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(ResponseEntity<?> resp) {
        return (Map<String, Object>) ((ApiResponse<?>) resp.getBody()).getData();
    }

    private static CreateFaqRequest faq(String q, String a) {
        CreateFaqRequest r = new CreateFaqRequest();
        r.setQuestion(q);
        r.setAnswer(a);
        return r;
    }

    @Test
    @DisplayName("FAQ 请求体接受下划线 image_urls / video_urls / content_type，也兼容驼峰")
    void faqRequestAcceptsSnakeCase() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        CreateFaqRequest snake = mapper.readValue("""
                {"question":"q","answer":"a","content_type":"MIXED",
                 "image_urls":["/uploads/knowledge/a.png"],"video_urls":["https://cdn.example.com/v.mp4"]}
                """, CreateFaqRequest.class);
        assertThat(snake.getImageUrls()).containsExactly("/uploads/knowledge/a.png");
        assertThat(snake.getVideoUrls()).containsExactly("https://cdn.example.com/v.mp4");
        assertThat(snake.getContentType()).isEqualTo("MIXED");

        CreateFaqRequest camel = mapper.readValue("{\"question\":\"q\",\"answer\":\"a\",\"imageUrls\":[\"https://x.com/1.png\"]}",
                CreateFaqRequest.class);
        assertThat(camel.getImageUrls()).containsExactly("https://x.com/1.png");

        UpdateFaqRequest update = mapper.readValue("{\"image_urls\":[],\"video_urls\":[\"https://x.com/v.mp4\"]}",
                UpdateFaqRequest.class);
        assertThat(update.getImageUrls()).isEmpty();
        assertThat(update.getVideoUrls()).containsExactly("https://x.com/v.mp4");
    }

    @Test
    @DisplayName("单条录入：地址不合法时返回 400 invalid_parameter，而不是 500")
    void createFaqInvalidMediaReturns400() {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        when(knowledgeBaseService.createFaq(eq("kb-1"), any(CreateFaqRequest.class)))
                .thenThrow(new IllegalArgumentException("图片地址格式不支持"));
        ResponseEntity<?> resp = controller.createFaq("kb-1", faq("q", "a"));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(data(resp).get("code")).isEqualTo("invalid_parameter");
    }

    @Test
    @DisplayName("批量录入：逐条返回结果，单条失败不影响其他条目")
    void batchCreateReportsPerItem() {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        CreateFaqRequest good = faq("三丽鸥在哪", "D区B1 DB135");
        CreateFaqRequest existing = faq("泡泡玛特在哪", "D区B1 DB183");
        CreateFaqRequest bad = faq("", "缺问题");
        CreateFaqRequest dupInRequest = faq("  三丽鸥在哪 ", "重复的一条");
        when(faqImportService.upsertForApi("kb-1", good, "SKIP"))
                .thenReturn(new FaqImportService.ApiUpsertResult("created", "faq-1", "INDEXED"));
        when(faqImportService.upsertForApi("kb-1", existing, "SKIP"))
                .thenReturn(new FaqImportService.ApiUpsertResult("skipped", "faq-old", null));
        when(faqImportService.upsertForApi("kb-1", bad, "SKIP"))
                .thenThrow(new IllegalArgumentException("FAQ 问题不能为空"));

        List<CreateFaqRequest> items = new ArrayList<>();
        items.add(good);
        items.add(existing);
        items.add(bad);
        items.add(null);
        items.add(dupInRequest);
        ResponseEntity<?> resp = controller.batchCreateFaqs("kb-1", new OpenKnowledgeBaseController.FaqBatchRequest(items));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> d = data(resp);
        assertThat(d).containsEntry("on_duplicate", "SKIP").containsEntry("total", 5).containsEntry("created", 1)
                .containsEntry("updated", 0).containsEntry("skipped", 1).containsEntry("failed", 3);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) d.get("results");
        assertThat(results.get(0)).containsEntry("success", true).containsEntry("action", "created")
                .containsEntry("faq_id", "faq-1").containsEntry("index_status", "INDEXED");
        assertThat(results.get(1)).containsEntry("success", true).containsEntry("action", "skipped")
                .containsEntry("faq_id", "faq-old").doesNotContainKey("index_status");
        assertThat(results.get(2)).containsEntry("success", false).containsEntry("code", "invalid_parameter")
                .containsEntry("error", "FAQ 问题不能为空");
        assertThat(results.get(3)).containsEntry("index", 3).containsEntry("success", false);
        assertThat(results.get(4)).containsEntry("success", false).containsEntry("code", "duplicate_in_request");
        verify(faqImportService, never()).upsertForApi(eq("kb-1"), eq(dupInRequest), any());
        verify(auditRecorder).record(eq("kb.faq_batch_create"), eq("KNOWLEDGE_BASE"), eq("kb-1"), eq("WARNING"),
                any(), eq("LOW"), eq("mode=SKIP,total=5,created=1,updated=0,skipped=1,failed=3"));
    }

    @Test
    @DisplayName("批量录入：ADD 模式同一请求里的重复问题也照常新增；非法 on_duplicate 返回 400")
    void batchCreateModes() {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        CreateFaqRequest a = faq("三丽鸥在哪", "1");
        CreateFaqRequest b = faq("三丽鸥在哪", "2");
        when(faqImportService.upsertForApi(eq("kb-1"), any(), eq("ADD")))
                .thenReturn(new FaqImportService.ApiUpsertResult("created", "faq-x", "INDEXED"));
        ResponseEntity<?> add = controller.batchCreateFaqs("kb-1",
                new OpenKnowledgeBaseController.FaqBatchRequest(List.of(a, b), "add"));
        assertThat(data(add)).containsEntry("created", 2).containsEntry("failed", 0);

        ResponseEntity<?> bad = controller.batchCreateFaqs("kb-1",
                new OpenKnowledgeBaseController.FaqBatchRequest(List.of(a), "REPLACE"));
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(data(bad).get("code")).isEqualTo("invalid_parameter");
        verify(faqImportService, times(2)).upsertForApi(any(), any(), any());
    }

    @Test
    @DisplayName("批量录入请求体：on_duplicate / onDuplicate、faqs / items 都能解析")
    void batchRequestJson() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        OpenKnowledgeBaseController.FaqBatchRequest snake = mapper.readValue(
                "{\"faqs\":[{\"question\":\"q\",\"answer\":\"a\"}],\"on_duplicate\":\"OVERWRITE\"}",
                OpenKnowledgeBaseController.FaqBatchRequest.class);
        assertThat(snake.faqs()).hasSize(1);
        assertThat(snake.onDuplicate()).isEqualTo("OVERWRITE");
        OpenKnowledgeBaseController.FaqBatchRequest camel = mapper.readValue(
                "{\"items\":[{\"question\":\"q\",\"answer\":\"a\"}],\"onDuplicate\":\"ADD\"}",
                OpenKnowledgeBaseController.FaqBatchRequest.class);
        assertThat(camel.faqs()).hasSize(1);
        assertThat(camel.onDuplicate()).isEqualTo("ADD");
    }

    @Test
    @DisplayName("批量录入：超过 100 条直接 400 too_many_faqs，不写入任何条目")
    void batchCreateRejectsTooMany() {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        List<CreateFaqRequest> items = new ArrayList<>();
        for (int i = 0; i <= OpenKnowledgeBaseController.MAX_BATCH_FAQS; i++) {
            items.add(faq("q" + i, "a"));
        }
        ResponseEntity<?> resp = controller.batchCreateFaqs("kb-1", new OpenKnowledgeBaseController.FaqBatchRequest(items));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(data(resp).get("code")).isEqualTo("too_many_faqs");
        verify(faqImportService, never()).upsertForApi(any(), any(), any());
    }

    @Test
    @DisplayName("批量录入：空列表 400；缺 kb:write 403；无管理权限 403")
    void batchCreateGuards() {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        ResponseEntity<?> empty = controller.batchCreateFaqs("kb-1", new OpenKnowledgeBaseController.FaqBatchRequest(List.of()));
        assertThat(empty.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ResponseEntity<?> nullBody = controller.batchCreateFaqs("kb-1", null);
        assertThat(nullBody.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        context(OpenApiScopes.KB_READ);
        ResponseEntity<?> noScope = controller.batchCreateFaqs("kb-1",
                new OpenKnowledgeBaseController.FaqBatchRequest(List.of(faq("q", "a"))));
        assertThat(noScope.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(data(noScope).get("code")).isEqualTo("scope_missing");

        context(OpenApiScopes.KB_WRITE);
        when(authorizationService.canManageKnowledgeBase(any(), eq(kb))).thenReturn(false);
        ResponseEntity<?> denied = controller.batchCreateFaqs("kb-1",
                new OpenKnowledgeBaseController.FaqBatchRequest(List.of(faq("q", "a"))));
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(data(denied).get("code")).isEqualTo("kb_out_of_scope");
        verify(faqImportService, never()).upsertForApi(any(), any(), any());
    }

    @Test
    @DisplayName("附件上传：图片走 saveFaqImage、视频走 saveFaqVideo，返回 url 与 type")
    void uploadMediaRoutesByExtension() {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        MockMultipartFile img = new MockMultipartFile("file", "logo.PNG", "image/png", new byte[]{1, 2, 3});
        MockMultipartFile vid = new MockMultipartFile("file", "intro.mp4", "video/mp4", new byte[]{4, 5});
        when(knowledgeBaseService.saveFaqImage(eq(img), any())).thenReturn("/uploads/knowledge/img_1.png");
        when(knowledgeBaseService.saveFaqVideo(eq(vid), any())).thenReturn("/uploads/knowledge/vid_1.mp4");

        ResponseEntity<?> r1 = controller.uploadFaqMedia("kb-1", img);
        assertThat(r1.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(data(r1)).containsEntry("url", "/uploads/knowledge/img_1.png").containsEntry("type", "image");

        ResponseEntity<?> r2 = controller.uploadFaqMedia("kb-1", vid);
        assertThat(data(r2)).containsEntry("url", "/uploads/knowledge/vid_1.mp4").containsEntry("type", "video");
    }

    @Test
    @DisplayName("附件上传：不支持的格式 400 unsupported_media_type；缺 kb:write 403")
    void uploadMediaGuards() {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        MockMultipartFile exe = new MockMultipartFile("file", "a.exe", "application/octet-stream", new byte[]{1});
        ResponseEntity<?> bad = controller.uploadFaqMedia("kb-1", exe);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(data(bad).get("code")).isEqualTo("unsupported_media_type");

        context(OpenApiScopes.KB_READ);
        MockMultipartFile img = new MockMultipartFile("file", "a.png", "image/png", new byte[]{1});
        ResponseEntity<?> noScope = controller.uploadFaqMedia("kb-1", img);
        assertThat(noScope.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(knowledgeBaseService, never()).saveFaqImage(any(), any());
        verify(knowledgeBaseService, never()).saveFaqVideo(any(), any());
    }
}
