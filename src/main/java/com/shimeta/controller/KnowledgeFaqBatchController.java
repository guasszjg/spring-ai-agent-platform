package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.FaqImportService;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** FAQ 批量导入、导出、索引状态与批量操作（只支持通用知识库） */
@RestController
@RequestMapping("/api/knowledge-bases")
public class KnowledgeFaqBatchController {

    private static final MediaType XLSX =
            MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    private final FaqImportService faqImportService;

    public KnowledgeFaqBatchController(FaqImportService faqImportService) {
        this.faqImportService = faqImportService;
    }

    /** mode：重复问题怎么处理；aliasMode：相似问法 MERGE 并入（默认）或 REPLACE 替换 */
    public record CommitRequest(String mode, String aliasMode) {
    }

    public record ReindexRequest(List<String> ids) {
    }

    public record BatchRequest(String action, List<String> ids, String category) {
    }

    @GetMapping("/{id}/faqs/import-template")
    public ResponseEntity<byte[]> template(@PathVariable String id) {
        return file("FAQ导入模板.xlsx", faqImportService.template(id, CurrentActor.get()));
    }

    @PostMapping("/{id}/faqs/import/preview")
    public ResponseEntity<ApiResponse<Map<String, Object>>> preview(@PathVariable String id,
                                                                    @RequestParam("file") MultipartFile file) {
        return ResponseEntity.ok(ApiResponse.ok(faqImportService.preview(id, file, CurrentActor.get())));
    }

    @GetMapping("/{id}/faqs/import/{previewId}/errors")
    public ResponseEntity<byte[]> previewErrors(@PathVariable String id, @PathVariable String previewId) {
        return file("FAQ导入失败行.xlsx", faqImportService.previewErrors(id, previewId, CurrentActor.get()));
    }

    @PostMapping("/{id}/faqs/import/{previewId}/commit")
    public ResponseEntity<ApiResponse<Map<String, Object>>> commit(@PathVariable String id, @PathVariable String previewId,
                                                                   @RequestBody(required = false) CommitRequest body) {
        Map<String, Object> result = faqImportService.commit(id, previewId, body == null ? null : body.mode(),
                body == null ? null : body.aliasMode(), CurrentActor.get());
        return ResponseEntity.ok(ApiResponse.ok("已导入，正在后台建索引", result));
    }

    @GetMapping("/{id}/faqs/index-status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> indexStatus(@PathVariable String id) {
        return ResponseEntity.ok(ApiResponse.ok(faqImportService.indexStatus(id, CurrentActor.get())));
    }

    @PostMapping("/{id}/faqs/reindex")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reindex(@PathVariable String id,
                                                                    @RequestBody(required = false) ReindexRequest body) {
        int n = faqImportService.reindex(id, body == null ? null : body.ids(), CurrentActor.get());
        return ResponseEntity.ok(ApiResponse.ok(n == 0 ? "没有需要重试的 FAQ" : "已重新排队建索引", Map.of("queued", n)));
    }

    @GetMapping("/{id}/faqs/export")
    public ResponseEntity<byte[]> export(@PathVariable String id,
                                         @RequestParam(required = false) String keyword,
                                         @RequestParam(required = false) String category,
                                         @RequestParam(required = false) String indexStatus,
                                         @RequestParam(required = false) String scope) {
        byte[] bytes = faqImportService.export(id, keyword, category, indexStatus,
                com.shimeta.service.FaqSearch.Scope.parse(scope), CurrentActor.get());
        return file("FAQ导出-" + LocalDate.now() + ".xlsx", bytes);
    }

    @PostMapping("/{id}/faqs/batch")
    public ResponseEntity<ApiResponse<Map<String, Object>>> batch(@PathVariable String id, @RequestBody BatchRequest body) {
        if (body == null) {
            throw new IllegalArgumentException("缺少请求内容");
        }
        return ResponseEntity.ok(ApiResponse.ok(faqImportService.batch(id, body.action(), body.ids(), body.category(), CurrentActor.get())));
    }

    private static ResponseEntity<byte[]> file(String name, byte[] bytes) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(XLSX);
        headers.setContentDisposition(ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build());
        headers.setCacheControl("no-store");
        return new ResponseEntity<>(bytes, headers, HttpStatus.OK);
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiResponse<Void>> forbidden(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
        boolean notFound = e.getMessage() != null && e.getMessage().startsWith("知识库不存在");
        return ResponseEntity.status(notFound ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST).body(ApiResponse.error(e.getMessage()));
    }
}
