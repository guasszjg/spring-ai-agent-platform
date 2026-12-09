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
    @DisplayName("路由：同一路径 POST /faqs，JSON 走原录入，multipart 走带文件录入")
    void createFaqRoutesByContentType() throws Exception {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        KnowledgeFaq saved = new KnowledgeFaq();
        saved.setId("faq-9");
        when(knowledgeBaseService.createFaq(eq("kb-1"), any(CreateFaqRequest.class))).thenReturn(saved);
        when(knowledgeBaseService.createFaqWithMedia(eq("kb-1"), any(CreateFaqRequest.class), any(), any())).thenReturn(saved);
        org.springframework.test.web.servlet.MockMvc mvc =
                org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/open/v1/knowledge-bases/kb-1/faqs")
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"answer\":\"a\",\"image_urls\":[\"https://x.com/1.png\"]}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        verify(knowledgeBaseService).createFaq(eq("kb-1"), any(CreateFaqRequest.class));

        MockMultipartFile img = new MockMultipartFile("file", "a.png", "image/png", new byte[]{1});
        MockMultipartFile vid = new MockMultipartFile("file", "b.mp4", "video/mp4", new byte[]{2});
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart("/open/v1/knowledge-bases/kb-1/faqs")
                        .file(img).file(vid)
                        .param("question", "三丽鸥在哪").param("answer", "D区B1 DB135").param("category", "商户")
                        .param("image_urls", "https://x.com/1.png", "https://x.com/2.png"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());
        org.mockito.ArgumentCaptor<CreateFaqRequest> req = org.mockito.ArgumentCaptor.forClass(CreateFaqRequest.class);
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<List<org.springframework.web.multipart.MultipartFile>> files =
                org.mockito.ArgumentCaptor.forClass(List.class);
        verify(knowledgeBaseService).createFaqWithMedia(eq("kb-1"), req.capture(), files.capture(), any());
        assertThat(req.getValue().getQuestion()).isEqualTo("三丽鸥在哪");
        assertThat(req.getValue().getCategory()).isEqualTo("商户");
        assertThat(req.getValue().getImageUrls()).containsExactly("https://x.com/1.png", "https://x.com/2.png");
        assertThat(files.getValue()).extracting(org.springframework.web.multipart.MultipartFile::getOriginalFilename)
                .containsExactly("a.png", "b.mp4");
        verify(knowledgeBaseService, times(1)).createFaq(any(), any(CreateFaqRequest.class));
    }

    @Test
    @DisplayName("带文件录入：超上限返回 400 media_limit_reached（整条未创建）")
    void createFaqMultipartLimit() {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        when(knowledgeBaseService.createFaqWithMedia(eq("kb-1"), any(), any(), any()))
                .thenThrow(new KnowledgeBaseService.FaqMediaException("media_limit_reached", "关联失败：图片共 10 张"));
        MockMultipartFile img = new MockMultipartFile("file", "a.png", "image/png", new byte[]{1});
        ResponseEntity<?> resp = controller.createFaqMultipart("kb-1", "q", "a", null, null, null, List.of(img), null);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(data(resp).get("code")).isEqualTo("media_limit_reached");
    }

    @Test
    @DisplayName("附件关联：部分成功返回 200，带逐个结果与剩余名额")
    void attachMediaPartial() {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        MockMultipartFile a = new MockMultipartFile("file", "a.png", "image/png", new byte[]{1});
        MockMultipartFile b = new MockMultipartFile("file", "b.png", "image/png", new byte[]{1});
        KnowledgeFaq faq = new KnowledgeFaq();
        faq.setId("faq-1");
        when(knowledgeBaseService.attachFaqMedia(eq("kb-1"), eq("faq-1"), eq(List.of(a, b)), any()))
                .thenReturn(new KnowledgeBaseService.FaqMediaAttachOutcome(List.of(
                        new KnowledgeBaseService.FaqMediaAttachResult(0, "a.png", "image", "/uploads/knowledge/img_1.png", null, null),
                        new KnowledgeBaseService.FaqMediaAttachResult(1, "b.png", "image", null, "media_limit_reached",
                                "关联失败：该 FAQ 的图片已达上限 9 个")), faq, 9, 0));

        ResponseEntity<?> resp = controller.attachFaqMedia("kb-1", "faq-1", List.of(a), List.of(b));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, Object> d = data(resp);
        assertThat(d).containsEntry("attached", 1).containsEntry("failed", 1)
                .containsEntry("image_count", 9).containsEntry("image_remaining", 0).containsEntry("video_remaining", 3);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) d.get("results");
        assertThat(rows.get(0)).containsEntry("success", true).containsEntry("url", "/uploads/knowledge/img_1.png");
        assertThat(rows.get(1)).containsEntry("success", false).containsEntry("code", "media_limit_reached");
    }

    @Test
    @DisplayName("附件关联：名额已满全部失败时返回 400 media_limit_reached，提示关联失败")
    void attachMediaAllFull() {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        MockMultipartFile a = new MockMultipartFile("file", "a.png", "image/png", new byte[]{1});
        when(knowledgeBaseService.attachFaqMedia(eq("kb-1"), eq("faq-1"), any(), any()))
                .thenReturn(new KnowledgeBaseService.FaqMediaAttachOutcome(List.of(
                        new KnowledgeBaseService.FaqMediaAttachResult(0, "a.png", "image", null, "media_limit_reached",
                                "关联失败：该 FAQ 的图片已达上限 9 个")), new KnowledgeFaq(), 9, 0));

        ResponseEntity<?> resp = controller.attachFaqMedia("kb-1", "faq-1", List.of(a), null);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        ApiResponse<?> body = (ApiResponse<?>) resp.getBody();
        assertThat(body.getMessage()).contains("关联失败");
        assertThat(data(resp)).containsEntry("code", "media_limit_reached").containsEntry("attached", 0);
    }

    @Test
    @DisplayName("附件关联：没有文件 400；超过 12 个 400 too_many_files；FAQ 不存在 404；缺 kb:write 403")
    void attachMediaGuards() {
        context(OpenApiScopes.KB_WRITE);
        manageable();
        ResponseEntity<?> none = controller.attachFaqMedia("kb-1", "faq-1", null, null);
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        List<org.springframework.web.multipart.MultipartFile> many = new ArrayList<>();
        for (int i = 0; i <= OpenKnowledgeBaseController.MAX_MEDIA_FILES_PER_REQUEST; i++) {
            many.add(new MockMultipartFile("file", i + ".png", "image/png", new byte[]{1}));
        }
        ResponseEntity<?> tooMany = controller.attachFaqMedia("kb-1", "faq-1", many, null);
        assertThat(tooMany.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(data(tooMany).get("code")).isEqualTo("too_many_files");

        MockMultipartFile a = new MockMultipartFile("file", "a.png", "image/png", new byte[]{1});
        when(knowledgeBaseService.attachFaqMedia(eq("kb-1"), eq("faq-x"), any(), any()))
                .thenThrow(new java.util.NoSuchElementException("FAQ 不存在或不属于该知识库: faq-x"));
        ResponseEntity<?> missing = controller.attachFaqMedia("kb-1", "faq-x", List.of(a), null);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(data(missing).get("code")).isEqualTo("faq_not_found");

        context(OpenApiScopes.KB_READ);
        ResponseEntity<?> noScope = controller.attachFaqMedia("kb-1", "faq-1", List.of(a), null);
        assertThat(noScope.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verify(knowledgeBaseService, times(1)).attachFaqMedia(any(), any(), any(), any());
    }
}
