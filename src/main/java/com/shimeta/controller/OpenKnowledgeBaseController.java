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
        return ResponseEntity.ok(ApiResponse.ok(knowledgeBaseService.searchFaqs(id, null, null, page, size)));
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
     * 上传 FAQ 附件（图片或视频），返回的 url 填入问答对的 image_urls / video_urls。
     */
    @PostMapping(value = "/{id}/faqs/media", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> uploadFaqMedia(@PathVariable String id, @RequestParam("file") MultipartFile file) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || !ctx.hasScope(OpenApiScopes.KB_WRITE)) {
            return error(HttpStatus.FORBIDDEN, "scope_missing", "当前凭证缺少 kb:write 权限");
        }
        KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
        if (kb == null || !authorizationService.canManageKnowledgeBase(ctx.asActor(), kb)) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", "无权向该知识库上传问答附件");
        }
        if (file == null || file.isEmpty()) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", "上传文件不能为空");
        }
        String kind = KnowledgeBaseService.faqMediaKind(file.getOriginalFilename());
        if (kind == null) {
            return error(HttpStatus.BAD_REQUEST, "unsupported_media_type",
                    "仅支持图片（PNG、JPG、JPEG、GIF、WEBP、SVG）或视频（MP4、WEBM、MOV）");
        }
        try {
            String url = "image".equals(kind)
                    ? knowledgeBaseService.saveFaqImage(file, ctx.asActor())
                    : knowledgeBaseService.saveFaqVideo(file, ctx.asActor());
            auditRecorder.record("kb.faq_media_upload", "KNOWLEDGE_BASE", id, "SUCCESS", null, "LOW",
                    kind + ":" + file.getOriginalFilename());
            usageRecorder.record("kb.faq_media_upload", null, null, 200, null, 20, 0, 0, null);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("url", url);
            data.put("type", kind);
            data.put("filename", file.getOriginalFilename());
            data.put("size", file.getSize());
            return ResponseEntity.ok(ApiResponse.ok("上传成功", data));
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, "invalid_parameter", e.getMessage());
        } catch (IllegalStateException e) {
            return error(HttpStatus.FORBIDDEN, "kb_out_of_scope", e.getMessage());
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "upload_failed", e.getMessage());
        }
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
    public ResponseEntity<?> retrieve(@PathVariable String id, @RequestBody Map<String, Object> body) {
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
        return ResponseEntity.ok(ApiResponse.ok(chunks));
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
