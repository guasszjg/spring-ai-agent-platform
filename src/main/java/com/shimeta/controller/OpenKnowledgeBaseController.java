package com.shimeta.controller;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.shimeta.model.ApiResponse;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.rag.RetrievedChunk;
import com.shimeta.rag.dto.CreateFaqRequest;
import com.shimeta.rag.dto.CreateKnowledgeBaseRequest;
import com.shimeta.rag.dto.UpdateFaqRequest;
import com.shimeta.rag.dto.UpdateKnowledgeBaseRequest;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.security.OpenApiContext;
import com.shimeta.security.OpenApiScopes;
import com.shimeta.service.AuditRecorder;
import com.shimeta.service.FaqImportService;
import com.shimeta.service.KnowledgeBaseService;
import com.shimeta.service.ResourceAuthorizationService;
import com.shimeta.service.UsageRecorder;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/open/v1/knowledge-bases")
public class OpenKnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final ResourceAuthorizationService authorizationService;
    private final AuditRecorder auditRecorder;
    private final UsageRecorder usageRecorder;

    /** 批量录入问答对单次上限。 */
    static final int MAX_BATCH_FAQS = 100;

    /** 单次上传关联 FAQ 附件的文件数上限（图片 9 + 视频 3）。 */
    static final int MAX_MEDIA_FILES_PER_REQUEST = KnowledgeBaseService.MAX_FAQ_IMAGES + KnowledgeBaseService.MAX_FAQ_VIDEOS;

    /**
     * 批量录入请求体：{"faqs": [...], "on_duplicate": "SKIP"}。faqs 也接受 "items"；
     * on_duplicate 为 SKIP（默认）/ OVERWRITE / ADD，也接受 "onDuplicate"。
     */
    public record FaqBatchRequest(@JsonAlias("items") List<CreateFaqRequest> faqs,
                                  @JsonProperty("on_duplicate") @JsonAlias("onDuplicate") String onDuplicate) {
        public FaqBatchRequest(List<CreateFaqRequest> faqs) {
            this(faqs, null);
        }
    }

    private final FaqImportService faqImportService;
    private com.shimeta.service.figure.KnowledgeFigureService figureService;
    private com.shimeta.service.figure.KnowledgeImageItemService imageItemService;
    private com.shimeta.config.PublicUrlResolver publicUrlResolver;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFigureServices(com.shimeta.service.figure.KnowledgeFigureService figureService,
                                  com.shimeta.service.figure.KnowledgeImageItemService imageItemService,
                                  com.shimeta.config.PublicUrlResolver publicUrlResolver) {
        this.figureService = figureService;
        this.imageItemService = imageItemService;
        this.publicUrlResolver = publicUrlResolver;
    }

    public OpenKnowledgeBaseController(KnowledgeBaseService knowledgeBaseService,
                                       KnowledgeBaseRepository knowledgeBaseRepository,
                                       ResourceAuthorizationService authorizationService,
                                       AuditRecorder auditRecorder,
                                       UsageRecorder usageRecorder,
                                       FaqImportService faqImportService) {
        this.faqImportService = faqImportService;
        this.knowledgeBaseService = knowledgeBaseService;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.authorizationService = authorizationService;
        this.auditRecorder = auditRecorder;
        this.usageRecorder = usageRecorder;
    }

    @GetMapping
    public ResponseEntity<?> listKnowledgeBases() {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_READ)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:read 权限");
        }
        List<KnowledgeBase> kbs = knowledgeBaseService.searchKnowledgeBases(null, null, 1, 1000, ctx.asActor(), null).getRecords();
        usageRecorder.record("kb.list", null, null, 200, null, 10, 0, 0, null);
        return ResponseEntity.ok(ApiResponse.ok(kbs));
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> getKnowledgeBase(@PathVariable String id) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_READ)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:read 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null) {
            return error(HttpStatus.NOT_FOUND, "kb_not_found", "知识库不存在");
        }
        if (!authorizationService.canViewKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权访问该知识库");
        }
        usageRecorder.record("kb.get", null, null, 200, null, 5, 0, 0, null);
        return ResponseEntity.ok(ApiResponse.ok(kb));
    }

    @PostMapping
    public ResponseEntity<?> createKnowledgeBase(@RequestBody CreateKnowledgeBaseRequest request) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        try {
            KnowledgeBase created = knowledgeBaseService.createKnowledgeBase(request);
            auditRecorder.record("kb.create", "KNOWLEDGE_BASE", created.getId(), "SUCCESS", null, "LOW", created.getName());
            usageRecorder.record("kb.create", null, null, 200, null, 15, 0, 0, null);
            return ResponseEntity.ok(ApiResponse.ok("创建成功", created));
        } catch (Exception e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", e.getMessage());
        }
    }

    @PutMapping("/{id}")
    public ResponseEntity<?> updateKnowledgeBase(@PathVariable String id, @RequestBody UpdateKnowledgeBaseRequest request) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        KnowledgeBase existing = knowledgeBaseRepository.findById(id).orElse(null);
        if (existing == null) {
            return error(HttpStatus.NOT_FOUND, "kb_not_found", "知识库不存在");
        }
        if (!authorizationService.canManageKnowledgeBase(ctx.asActor(), existing)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权修改该知识库");
        }
        try {
            KnowledgeBase updated = knowledgeBaseService.updateKnowledgeBase(id, request);
            auditRecorder.record("kb.update", "KNOWLEDGE_BASE", id, "SUCCESS", null, "LOW", updated.getName());
            usageRecorder.record("kb.update", null, null, 200, null, 15, 0, 0, null);
            return ResponseEntity.ok(ApiResponse.ok("更新成功", updated));
        } catch (Exception e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", e.getMessage());
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteKnowledgeBase(@PathVariable String id) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        KnowledgeBase existing = knowledgeBaseRepository.findById(id).orElse(null);
        if (existing == null) {
            return error(HttpStatus.NOT_FOUND, "kb_not_found", "知识库不存在");
        }
        if (!authorizationService.canManageKnowledgeBase(ctx.asActor(), existing)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权删除该知识库");
        }
        try {
            knowledgeBaseService.deleteKnowledgeBase(id);
            auditRecorder.record("kb.delete", "KNOWLEDGE_BASE", id, "SUCCESS", null, "MEDIUM", existing.getName());
            usageRecorder.record("kb.delete", null, null, 200, null, 15, 0, 0, null);
            return ResponseEntity.ok(ApiResponse.ok("删除成功", Map.of("id", id)));
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "kb_error", e.getMessage());
        }
    }

    @PostMapping(value = "/{id}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> uploadDocument(@PathVariable String id, @RequestParam("file") MultipartFile file) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null) {
            return error(HttpStatus.NOT_FOUND, "kb_not_found", "知识库不存在");
        }
        if (!authorizationService.canManageKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权向该知识库上传文档");
        }
        try {
            List<KnowledgeDocument> uploaded = knowledgeBaseService.uploadDocuments(id, List.of(file));
            auditRecorder.record("kb.doc_upload", "KNOWLEDGE_BASE", id, "SUCCESS", null, "LOW", file.getOriginalFilename());
            usageRecorder.record("kb.doc_upload", null, null, 200, null, 50, 0, 0, null);
            return ResponseEntity.ok(ApiResponse.ok("上传成功", uploaded));
        } catch (Exception e) {
            return error(HttpStatus.BAD_REQUEST, "upload_failed", e.getMessage());
        }
    }

    @GetMapping("/{id}/documents")
    public ResponseEntity<?> listDocuments(@PathVariable String id,
                                           @RequestParam(defaultValue = "1") int page,
                                           @RequestParam(defaultValue = "20") int size) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_READ)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:read 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null) {
            return error(HttpStatus.NOT_FOUND, "kb_not_found", "知识库不存在");
        }
        if (!authorizationService.canViewKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权查看该知识库文档");
        }
        return ResponseEntity.ok(ApiResponse.ok(knowledgeBaseService.searchDocuments(id, null, null, page, size)));
    }

    @DeleteMapping("/{id}/documents/{docId}")
    public ResponseEntity<?> deleteDocument(@PathVariable String id, @PathVariable String docId) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null || !authorizationService.canManageKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权删除该文档");
        }
        knowledgeBaseService.deleteDocument(id, docId);
        auditRecorder.record("kb.doc_delete", "KNOWLEDGE_BASE", id, "SUCCESS", null, "LOW", docId);
        return ResponseEntity.ok(ApiResponse.ok("文档删除成功", Map.of("doc_id", docId)));
    }

    @GetMapping("/{id}/faqs")
    public ResponseEntity<?> listFaqs(@PathVariable String id,
                                      @RequestParam(required = false) String keyword,
                                      @RequestParam(required = false) String category,
                                      @RequestParam(required = false) String scope,
                                      @RequestParam(defaultValue = "1") int page,
                                      @RequestParam(defaultValue = "20") int size) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_READ)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:read 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null || !authorizationService.canViewKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权查看该知识库问答对");
        }
        return ResponseEntity.ok(ApiResponse.ok(knowledgeBaseService.searchFaqs(id, keyword, category,
                com.shimeta.service.FaqSearch.Scope.parse(scope), page, Math.min(Math.max(size, 1), 100), ctx.asActor())));
    }

    @PostMapping("/{id}/faqs")
    public ResponseEntity<?> createFaq(@PathVariable String id, @RequestBody CreateFaqRequest req) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null || !authorizationService.canManageKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权创建问答对");
        }
        try {
            KnowledgeFaq faq = knowledgeBaseService.createFaq(id, req);
            return ResponseEntity.ok(ApiResponse.ok("创建问答成功", faq));
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", e.getMessage());
        } catch (IllegalStateException e) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", e.getMessage());
        }
    }

    /**
     * 录入问答对并一起上传附件（multipart）：字段与 JSON 录入相同，另加 file（可重复，也接受 files）。
     * 文件和外部链接合计超过图片 9 张、视频 3 个，或任一文件格式 / 大小不合格时，整条不创建、文件不保存。
     */
    @PostMapping(value = "/{id}/faqs", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> createFaqMultipart(@PathVariable String id,
                                                @RequestParam(value = "question", required = false) String question,
                                                @RequestParam(value = "answer", required = false) String answer,
                                                @RequestParam(value = "category", required = false) String category,
                                                @RequestParam(value = "image_urls", required = false) List<String> imageUrls,
                                                @RequestParam(value = "video_urls", required = false) List<String> videoUrls,
                                                @RequestParam(value = "file", required = false) List<MultipartFile> file,
                                                @RequestParam(value = "files", required = false) List<MultipartFile> filesAlias) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null || !authorizationService.canManageKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权创建问答对");
        }
        List<MultipartFile> files = new ArrayList<>();
        if (file != null) {
            files.addAll(file);
        }
        if (filesAlias != null) {
            files.addAll(filesAlias);
        }
        if (files.size() > MAX_MEDIA_FILES_PER_REQUEST) {
            return error(HttpStatus.BAD_REQUEST, "too_many_files",
                    "单次最多上传 " + MAX_MEDIA_FILES_PER_REQUEST + " 个文件（图片 9 张 + 视频 3 个），本次 " + files.size() + " 个");
        }
        CreateFaqRequest req = new CreateFaqRequest();
        req.setQuestion(question);
        req.setAnswer(answer);
        if (category != null && !category.isBlank()) {
            req.setCategory(category);
        }
        req.setImageUrls(imageUrls);
        req.setVideoUrls(videoUrls);
        try {
            KnowledgeFaq faq = knowledgeBaseService.createFaqWithMedia(id, req, files, ctx.asActor());
            auditRecorder.record("kb.faq_create_with_media", "KNOWLEDGE_BASE", id, "SUCCESS", null, "LOW",
                    "faq=" + faq.getId() + ",files=" + files.size());
            usageRecorder.record("kb.faq_create", null, null, 200, null, 20, 0, 0, null);
            return ResponseEntity.ok(ApiResponse.ok("创建问答成功", faq));
        } catch (KnowledgeBaseService.FaqMediaException e) {
            return error(HttpStatus.BAD_REQUEST, e.getCode(), e.getMessage());
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", e.getMessage());
        } catch (IllegalStateException e) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", e.getMessage());
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "upload_failed", e.getMessage());
        }
    }

    /**
     * 批量录入问答对：每条独立保存，单条失败不影响其他条目，逐条返回结果。
     */
    @PostMapping("/{id}/faqs/batch")
    public ResponseEntity<?> batchCreateFaqs(@PathVariable String id, @RequestBody(required = false) FaqBatchRequest body) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null || !authorizationService.canManageKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权创建问答对");
        }
        List<CreateFaqRequest> items = body == null ? null : body.faqs();
        if (items == null || items.isEmpty()) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", "faqs 不能为空");
        }
        if (items.size() > MAX_BATCH_FAQS) {
            return error(HttpStatus.BAD_REQUEST, "too_many_faqs",
                    "单次最多录入 " + MAX_BATCH_FAQS + " 条问答对，本次 " + items.size() + " 条");
        }
        String mode;
        try {
            mode = FaqImportService.normalizeDuplicateMode(body.onDuplicate());
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", e.getMessage());
        }
        boolean dedupe = !FaqImportService.MODE_ADD.equals(mode);
        Map<String, Integer> firstIndexByQuestion = new java.util.HashMap<>();
        List<Map<String, Object>> results = new ArrayList<>(items.size());
        int created = 0;
        int updated = 0;
        int skipped = 0;
        for (int i = 0; i < items.size(); i++) {
            CreateFaqRequest item = items.get(i);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", i);
            if (item == null) {
                fail(row, "invalid_parameter", "条目为空");
                results.add(row);
                continue;
            }
            row.put("question", item.getQuestion());
            String key = FaqImportService.questionKey(item.getQuestion());
            if (dedupe && !key.isEmpty()) {
                Integer first = firstIndexByQuestion.putIfAbsent(key, i);
                if (first != null) {
                    // 同一请求里问题重复：只处理第一条，避免 OVERWRITE 时后一条悄悄覆盖前一条
                    fail(row, "duplicate_in_request", "与第 " + first + " 条（index）问题重复，本条未处理");
                    results.add(row);
                    continue;
                }
            }
            try {
                FaqImportService.ApiUpsertResult r = faqImportService.upsertForApi(id, item, mode);
                row.put("success", true);
                row.put("action", r.action());
                row.put("faq_id", r.faqId());
                if (r.indexStatus() != null) {
                    row.put("index_status", r.indexStatus());
                }
                switch (r.action()) {
                    case FaqImportService.ACTION_CREATED -> created++;
                    case FaqImportService.ACTION_UPDATED -> updated++;
                    default -> skipped++;
                }
            } catch (IllegalArgumentException e) {
                fail(row, "invalid_parameter", e.getMessage());
            } catch (Exception e) {
                fail(row, "faq_create_failed", e.getMessage());
            }
            results.add(row);
        }
        int succeeded = created + updated + skipped;
        int failed = items.size() - succeeded;
        auditRecorder.record("kb.faq_batch_create", "KNOWLEDGE_BASE", id, failed == 0 ? "SUCCESS" : (succeeded == 0 ? "ERROR" : "WARNING"),
                null, updated > 0 ? "MEDIUM" : "LOW", "mode=" + mode + ",total=" + items.size() + ",created=" + created
                        + ",updated=" + updated + ",skipped=" + skipped + ",failed=" + failed);
        usageRecorder.record("kb.faq_batch_create", null, null, 200, null, 15 + items.size(), 0, 0, null);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("on_duplicate", mode);
        data.put("total", items.size());
        data.put("created", created);
        data.put("updated", updated);
        data.put("skipped", skipped);
        data.put("failed", failed);
        data.put("results", results);
        String message = failed == 0 ? "批量录入成功" : "批量录入完成，" + failed + " 条失败";
        return ResponseEntity.ok(ApiResponse.ok(message, data));
    }

    /**
     * 上传图片 / 视频并直接关联到指定 FAQ，一次可传多个文件（表单字段 file，可重复；也接受 files）。
     * 按顺序处理，图片最多 9 张、视频最多 3 个（含已有附件）；名额用完的文件不保存、标为 media_limit_reached。
     * 至少一个成功时返回 200，全部失败时返回 400，两种情况都带逐个文件的结果。
     */
    @PostMapping(value = "/{id}/faqs/{faqId}/media", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> attachFaqMedia(@PathVariable String id, @PathVariable String faqId,
                                            @RequestParam(value = "file", required = false) List<MultipartFile> file,
                                            @RequestParam(value = "files", required = false) List<MultipartFile> filesAlias) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null || !authorizationService.canManageKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权修改该知识库问答对");
        }
        List<MultipartFile> files = new ArrayList<>();
        if (file != null) {
            files.addAll(file);
        }
        if (filesAlias != null) {
            files.addAll(filesAlias);
        }
        if (files.isEmpty()) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", "请用表单字段 file 上传至少一个文件");
        }
        if (files.size() > MAX_MEDIA_FILES_PER_REQUEST) {
            return error(HttpStatus.BAD_REQUEST, "too_many_files",
                    "单次最多上传 " + MAX_MEDIA_FILES_PER_REQUEST + " 个文件（图片 9 张 + 视频 3 个），本次 " + files.size() + " 个");
        }
        KnowledgeBaseService.FaqMediaAttachOutcome outcome;
        try {
            outcome = knowledgeBaseService.attachFaqMedia(id, faqId, files, ctx.asActor());
        } catch (java.util.NoSuchElementException e) {
            return error(HttpStatus.NOT_FOUND, "faq_not_found", e.getMessage());
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", e.getMessage());
        } catch (IllegalStateException e) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", e.getMessage());
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "upload_failed", e.getMessage());
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        int attached = 0;
        for (KnowledgeBaseService.FaqMediaAttachResult r : outcome.results()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("index", r.index());
            row.put("filename", r.filename());
            row.put("type", r.type());
            row.put("success", r.success());
            if (r.success()) {
                row.put("url", r.url());
                attached++;
            } else {
                row.put("code", r.code());
                row.put("error", r.error());
            }
            rows.add(row);
        }
        int failed = rows.size() - attached;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("faq_id", faqId);
        data.put("attached", attached);
        data.put("failed", failed);
        data.put("image_count", outcome.imageCount());
        data.put("video_count", outcome.videoCount());
        data.put("image_remaining", KnowledgeBaseService.MAX_FAQ_IMAGES - outcome.imageCount());
        data.put("video_remaining", KnowledgeBaseService.MAX_FAQ_VIDEOS - outcome.videoCount());
        data.put("results", rows);

        if (attached == 0) {
            String code = rows.stream().map(r -> (String) r.get("code")).distinct().count() == 1
                    ? (String) rows.get(0).get("code") : "media_attach_failed";
            auditRecorder.record("kb.faq_media_attach", "KNOWLEDGE_BASE", id, "ERROR", code, "LOW",
                    "faq=" + faqId + ",attached=0,failed=" + failed);
            data.put("code", code);
            OpenApiContext c = OpenApiContext.get();
            if (c != null) {
                data.put("request_id", c.getRequestId());
            }
            String message = "media_limit_reached".equals(code)
                    ? "关联失败：该 FAQ 的附件名额已满（图片最多 9 张、视频最多 3 个）"
                    : "关联失败：" + rows.get(0).get("error");
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.error(message, data));
        }
        auditRecorder.record("kb.faq_media_attach", "KNOWLEDGE_BASE", id, failed == 0 ? "SUCCESS" : "WARNING", null, "LOW",
                "faq=" + faqId + ",attached=" + attached + ",failed=" + failed);
        usageRecorder.record("kb.faq_media_attach", null, null, 200, null, 20, 0, 0, null);
        String message = failed == 0 ? "已关联 " + attached + " 个附件" : "已关联 " + attached + " 个附件，" + failed + " 个失败";
        return ResponseEntity.ok(ApiResponse.ok(message, data));
    }

    @PutMapping("/{id}/faqs/{faqId}")
    public ResponseEntity<?> updateFaq(@PathVariable String id, @PathVariable String faqId, @RequestBody UpdateFaqRequest req) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null || !authorizationService.canManageKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权更新问答对");
        }
        try {
            KnowledgeFaq faq = knowledgeBaseService.updateFaq(id, faqId, req);
            return ResponseEntity.ok(ApiResponse.ok("更新问答成功", faq));
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", e.getMessage());
        } catch (IllegalStateException e) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", e.getMessage());
        }
    }

    @DeleteMapping("/{id}/faqs/{faqId}")
    public ResponseEntity<?> deleteFaq(@PathVariable String id, @PathVariable String faqId) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null || !authorizationService.canManageKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权删除问答对");
        }
        try {
            knowledgeBaseService.deleteFaq(id, faqId);
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", e.getMessage());
        } catch (IllegalStateException e) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", e.getMessage());
        }
        return ResponseEntity.ok(ApiResponse.ok("删除问答成功", Map.of("faq_id", faqId)));
    }

    @PostMapping("/{id}/retrieve")
    public ResponseEntity<?> retrieve(@PathVariable String id, @RequestBody Map<String, Object> body,
                                      jakarta.servlet.http.HttpServletRequest httpRequest) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_READ)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:read 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null || !authorizationService.canUseKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权检索该知识库");
        }
        String query = body.get("query") != null ? body.get("query").toString() : "";
        if (query.isBlank()) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", "检索关键词 query 不能为空");
        }
        int topK = body.get("top_k") instanceof Number n ? n.intValue() : 3;
        List<RetrievedChunk> chunks = knowledgeBaseService.retrieveChunks(id, query, topK);
        usageRecorder.record("kb.retrieve", null, null, 200, null, 25, 0, 0, null);
        boolean withFigures = Boolean.TRUE.equals(body.get("with_figures")) || Boolean.TRUE.equals(body.get("withFigures"));
        if (!withFigures) {
            // 不传 with_figures 时保持原来的返回（分块数组），老客户端不受影响
            return ResponseEntity.ok(ApiResponse.ok(chunks));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("chunks", chunks);
        List<Map<String, Object>> attachments = List.of();
        Map<String, Object> chunkAttachments = new LinkedHashMap<>();
        if (figureService != null && kb.textImageMode() && !chunks.isEmpty()) {
            String base = publicUrlResolver == null ? "" : publicUrlResolver.baseUrl(httpRequest);
            List<com.shimeta.service.figure.KnowledgeFigureService.ChunkRef> refs = new ArrayList<>();
            for (RetrievedChunk c : chunks) {
                Object fid = c.metadata() == null ? null : c.metadata().get("figureId");
                refs.add(new com.shimeta.service.figure.KnowledgeFigureService.ChunkRef(c.chunkId(), c.parentChunkId(),
                        fid == null ? null : String.valueOf(fid), c.score()));
            }
            var selection = figureService.finalSelection(id, refs, query, ctx.asActor());
            attachments = com.shimeta.service.OpenChatService.openAttachments(selection.attachments(), base);
            figureService.figuresForChunks(id, refs, query, ctx.asActor()).forEach((chunkId, list) ->
                    chunkAttachments.put(chunkId, com.shimeta.service.OpenChatService.openAttachments(list, base)));
        }
        // attachments：按回答规则整次会带的图（和对话接口一致）；chunk_attachments：每个分块自己关联的图
        data.put("attachments", attachments);
        data.put("chunk_attachments", chunkAttachments);
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    /**
     * M4 以图检索：用一句话（query）或一张图（image，base64 或 data:image/...;base64,...）按画面内容找图。
     * 知识库要开「以图检索」。返回最像的 top_k 张（默认 5，最多 20），每张带相似度和是否达到门槛（passed）。
     */
    @PostMapping("/{id}/figures/search")
    public ResponseEntity<?> searchFigures(@PathVariable String id, @RequestBody Map<String, Object> body,
                                           jakarta.servlet.http.HttpServletRequest httpRequest) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_READ)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:read 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null || !authorizationService.canUseKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权检索该知识库");
        }
        if (figureService == null) {
            return error(HttpStatus.NOT_IMPLEMENTED, "not_supported", "以图检索不可用");
        }
        String query = body == null || body.get("query") == null ? null : body.get("query").toString();
        byte[] image = null;
        if (body != null && body.get("image") instanceof String raw && !raw.isBlank()) {
            String b64 = raw.trim();
            int comma = b64.startsWith("data:") ? b64.indexOf(',') : -1;
            if (comma >= 0) {
                b64 = b64.substring(comma + 1);
            }
            try {
                image = java.util.Base64.getDecoder().decode(b64.replaceAll("\\s", ""));
            } catch (IllegalArgumentException e) {
                return error(HttpStatus.BAD_REQUEST, "invalid_parameter", "image 不是有效的 base64");
            }
            if (image.length > 10L * 1024 * 1024) {
                return error(HttpStatus.BAD_REQUEST, "invalid_parameter", "图片不能超过 10 MB");
            }
        }
        if ((query == null || query.isBlank()) && image == null) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", "query 和 image 至少传一个");
        }
        int topK = body.get("top_k") instanceof Number n ? n.intValue() : 5;
        try {
            List<Map<String, Object>> rows = figureService.vectorSearch(id, query, image, topK, ctx.asActor());
            String base = publicUrlResolver == null ? "" : publicUrlResolver.baseUrl(httpRequest);
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                if (!(r.get("figure") instanceof com.shimeta.model.ChatAttachment a)) {
                    continue;
                }
                List<Map<String, Object>> fig = com.shimeta.service.OpenChatService.openAttachments(List.of(a), base);
                if (fig.isEmpty()) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>(fig.get(0));
                m.put("score", r.get("score"));
                m.put("passed", r.get("passed"));
                out.add(m);
            }
            usageRecorder.record("kb.figure_search", null, null, 200, null, 25, 0, 0, null);
            return ResponseEntity.ok(ApiResponse.ok(out));
        } catch (IllegalStateException e) {
            boolean denied = e.getMessage() != null && e.getMessage().startsWith("权限不足");
            return error(denied ? HttpStatus.FORBIDDEN : HttpStatus.BAD_GATEWAY, denied ? "kb_out_of_scope" : "upstream_error", e.getMessage());
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", e.getMessage());
        }
    }

    // ==================== 图片库（图文知识库 M2b） ====================

    /** 图片库操作统一的权限和错误处理；write 为真时要 kb:write */
    private ResponseEntity<?> imageItems(boolean write, java.util.function.Supplier<Object> action, String message) {
        OpenApiContext ctx = OpenApiContext.get();
        String scope = write ? OpenApiScopes.KB_WRITE : OpenApiScopes.KB_READ;
        if (ctx == null || !ctx.hasScope(scope)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 " + scope + " 权限");
        }
        if (imageItemService == null) {
            return error(HttpStatus.NOT_IMPLEMENTED, "not_supported", "图片库不可用");
        }
        try {
            Object data = action.get();
            return ResponseEntity.ok(message == null ? ApiResponse.ok(data) : ApiResponse.ok(message, data));
        } catch (IllegalStateException e) {
            boolean denied = e.getMessage() != null && e.getMessage().startsWith("权限不足");
            return error(denied ? HttpStatus.FORBIDDEN : HttpStatus.BAD_REQUEST, denied ? "kb_out_of_scope" : "invalid_parameter", e.getMessage());
        } catch (IllegalArgumentException e) {
            boolean missing = e.getMessage() != null && (e.getMessage().startsWith("知识库不存在") || e.getMessage().startsWith("图片不存在"));
            return error(missing ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST, missing ? "not_found" : "invalid_parameter", e.getMessage());
        }
    }

    /** 图片地址补成完整网址 */
    @SuppressWarnings("unchecked")
    private Object absoluteUrls(Object data, jakarta.servlet.http.HttpServletRequest req) {
        String base = publicUrlResolver == null ? "" : publicUrlResolver.baseUrl(req);
        java.util.function.Consumer<Map<String, Object>> fix = m -> {
            for (String k : List.of("url", "thumbnailUrl")) {
                if (m.get(k) instanceof String s) {
                    m.put(k, com.shimeta.config.PublicUrlResolver.absolute(List.of(s), base).get(0));
                }
            }
        };
        if (data instanceof Map<?, ?> m) {
            if (m.get("items") instanceof List<?> items) {
                items.forEach(i -> { if (i instanceof Map<?, ?> im) fix.accept((Map<String, Object>) im); });
            } else {
                fix.accept((Map<String, Object>) m);
            }
        }
        return data;
    }

    /** 图片库列表：status 为空 / PENDING / FAILED / NO_RESULT / DISABLED */
    @GetMapping("/{id}/image-items")
    public ResponseEntity<?> listImageItems(@PathVariable String id,
                                            @RequestParam(required = false) String keyword,
                                            @RequestParam(required = false) String status,
                                            @RequestParam(defaultValue = "1") int page,
                                            @RequestParam(defaultValue = "24") int size,
                                            jakarta.servlet.http.HttpServletRequest req) {
        return imageItems(false, () -> absoluteUrls(imageItemService.list(id, keyword, status, page, size,
                OpenApiContext.get().asActor()), req), null);
    }

    /** 上传图片：files 可多张（一次最多 20），captions 按顺序对应每张的说明，可不传 */
    @PostMapping(value = "/{id}/image-items", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> uploadImageItems(@PathVariable String id, @RequestParam("files") List<MultipartFile> files,
                                              jakarta.servlet.http.HttpServletRequest req) {
        String[] values = req.getParameterValues("captions");
        List<String> captions = values == null ? null : java.util.Arrays.asList(values);
        ResponseEntity<?> res = imageItems(true, () -> imageItemService.upload(id, files, captions, OpenApiContext.get().asActor()), "图片已上传");
        if (res.getStatusCode().is2xxSuccessful()) {
            auditRecorder.record("kb.image_upload", "KNOWLEDGE_BASE", id, "SUCCESS", null, "LOW", files.size() + " 张");
            usageRecorder.record("kb.image_upload", null, null, 200, null, 30, 0, 0, null);
        }
        return res;
    }

    /** 改一张图：caption 说明、description 描述（空字符串清空）、enabled 启停，不传的不改 */
    @PutMapping("/{id}/image-items/{figureId}")
    public ResponseEntity<?> patchImageItem(@PathVariable String id, @PathVariable String figureId,
                                            @RequestBody com.shimeta.service.figure.KnowledgeImageItemService.ItemPatch body,
                                            jakarta.servlet.http.HttpServletRequest req) {
        return imageItems(true, () -> absoluteUrls(imageItemService.patch(id, figureId, body, OpenApiContext.get().asActor()), req), "已保存");
    }

    /** 批量：{"ids": [...], "enabled": true/false, "caption": "...", "caption_mode": "REPLACE|PREFIX|APPEND|CLEAR"} */
    public record ImageBatchRequest(List<String> ids, Boolean enabled, String caption,
                                    @JsonProperty("caption_mode") @JsonAlias("captionMode") String captionMode) {
    }

    @PostMapping("/{id}/image-items/batch")
    public ResponseEntity<?> batchImageItems(@PathVariable String id, @RequestBody ImageBatchRequest body) {
        return imageItems(true, () -> imageItemService.batch(id, body == null ? null
                : new com.shimeta.service.figure.KnowledgeImageItemService.BatchPatch(body.ids(), body.enabled(), body.caption(), body.captionMode()),
                OpenApiContext.get().asActor()), "已修改");
    }

    public record ImageDeleteRequest(List<String> ids) {
    }

    @PostMapping("/{id}/image-items/delete")
    public ResponseEntity<?> deleteImageItems(@PathVariable String id, @RequestBody ImageDeleteRequest body) {
        ResponseEntity<?> res = imageItems(true, () -> imageItemService.delete(id, body == null ? null : body.ids(), OpenApiContext.get().asActor()), "已删除");
        if (res.getStatusCode().is2xxSuccessful()) {
            auditRecorder.record("kb.image_delete", "KNOWLEDGE_BASE", id, "SUCCESS", null, "LOW", String.valueOf(body == null ? 0 : body.ids().size()));
        }
        return res;
    }

    @DeleteMapping("/{id}/image-items/{figureId}")
    public ResponseEntity<?> deleteImageItem(@PathVariable String id, @PathVariable String figureId) {
        ResponseEntity<?> res = imageItems(true, () -> imageItemService.delete(id, List.of(figureId), OpenApiContext.get().asActor()), "已删除");
        if (res.getStatusCode().is2xxSuccessful()) {
            auditRecorder.record("kb.image_delete", "KNOWLEDGE_BASE", id, "SUCCESS", null, "LOW", figureId);
        }
        return res;
    }

    private static void fail(Map<String, Object> row, String code, String message) {
        row.put("success", false);
        row.put("code", code);
        row.put("error", message);
    }

    private ResponseEntity<ApiResponse<Map<String, Object>>> error(HttpStatus status, String code, String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx != null) {
            data.put("request_id", ctx.getRequestId());
        }
        return ResponseEntity.status(status).body(ApiResponse.error(message, data));
    }
}
