package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.PageResult;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.KnowledgeDocumentDetailService;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Supplier;

/** 文档详情页：元数据、切片浏览与搜索、切片启停、导出、重新解析 */
@RestController
@RequestMapping("/api/knowledge-bases/{id}/documents/{docId}")
public class KnowledgeDocumentDetailController {

    private final KnowledgeDocumentDetailService service;

    public KnowledgeDocumentDetailController(KnowledgeDocumentDetailService service) {
        this.service = service;
    }

    @GetMapping("/detail")
    public ResponseEntity<ApiResponse<Map<String, Object>>> detail(@PathVariable String id, @PathVariable String docId) {
        return wrap(() -> service.detail(id, docId, CurrentActor.get()), null);
    }

    @GetMapping("/chunks")
    public ResponseEntity<ApiResponse<PageResult<Map<String, Object>>>> chunks(
            @PathVariable String id, @PathVariable String docId,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return wrap(() -> service.chunks(id, docId, keyword, status, page, size, CurrentActor.get()), null);
    }

    @PatchMapping("/chunks/{chunkId}")
    public ResponseEntity<ApiResponse<Void>> setEnabled(@PathVariable String id, @PathVariable String docId,
                                                        @PathVariable String chunkId,
                                                        @RequestBody Map<String, Object> body) {
        Object enabled = body == null ? null : body.get("enabled");
        if (!(enabled instanceof Boolean on)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("请指定 enabled"));
        }
        return wrap(() -> {
            service.setChunkEnabled(id, docId, chunkId, on, CurrentActor.get());
            return null;
        }, on ? "切片已启用" : "切片已停用，不再参与检索");
    }

    @PostMapping("/reparse")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reparse(@PathVariable String id, @PathVariable String docId,
                                                                    @RequestBody(required = false) Map<String, Object> body) {
        Object settings = body == null ? null : body.get("chunkSettings");
        String json;
        try {
            json = settings == null ? null : settings instanceof String s ? s
                    : new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(settings);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(ApiResponse.error("分块设置格式不正确"));
        }
        return wrap(() -> service.reparse(id, docId, json, CurrentActor.get()), "已按新的分块设置重新解析");
    }

    @GetMapping("/chunks/export")
    public ResponseEntity<?> export(@PathVariable String id, @PathVariable String docId) {
        try {
            byte[] csv = service.exportCsv(id, docId, CurrentActor.get());
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                            .filename("chunks-" + docId + ".csv", StandardCharsets.UTF_8).build().toString())
                    .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                    .body(csv);
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    private static <T> ResponseEntity<ApiResponse<T>> wrap(Supplier<T> action, String message) {
        try {
            T data = action.get();
            return ResponseEntity.ok(message == null ? ApiResponse.ok(data) : ApiResponse.ok(message, data));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }
}
