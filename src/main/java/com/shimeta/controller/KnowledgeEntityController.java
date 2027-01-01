package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.entity.KnowledgeEntityService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** v2.3.0 结构化条目：列表、启停、重新提取、是否参与回答 */
@RestController
public class KnowledgeEntityController {

    private final KnowledgeEntityService service;

    public KnowledgeEntityController(KnowledgeEntityService service) {
        this.service = service;
    }

    public record StatusRequest(List<String> ids, Boolean enabled) {
    }

    public record SwitchRequest(Boolean enabled) {
    }

    public record PreviewRequest(String query) {
    }

    public record AliasRequest(String aliasKeys, Boolean typoSuggest) {
    }

    @PutMapping("/api/knowledge-bases/{id}/entities/aliases")
    public ResponseEntity<ApiResponse<Map<String, Object>>> aliases(@PathVariable String id, @RequestBody AliasRequest body) {
        return wrap(() -> service.setAliasSettings(id, body == null ? null : body.aliasKeys(),
                body == null ? null : body.typoSuggest(), CurrentActor.get()), "已保存");
    }

    /** 人工确认 / 排除 / 撤销标签：{"ids": [...], "tag": "火锅", "action": "CONFIRM|EXCLUDE|CLEAR"} */
    public record DecideRequest(List<String> ids, String tag, String action) {
    }

    @PostMapping("/api/knowledge-bases/{id}/entities/decide")
    public ResponseEntity<ApiResponse<Map<String, Object>>> decide(@PathVariable String id, @RequestBody DecideRequest body) {
        return wrap(() -> service.decide(id, body == null ? null : body.ids(), body == null ? null : body.tag(),
                body == null ? null : body.action(), CurrentActor.get()), null);
    }

    @PostMapping("/api/knowledge-bases/{id}/entities/preview")
    public ResponseEntity<ApiResponse<Map<String, Object>>> preview(@PathVariable String id, @RequestBody PreviewRequest body) {
        return wrap(() -> service.preview(id, body == null ? "" : body.query(), CurrentActor.get()), null);
    }

    @GetMapping("/api/knowledge-bases/{id}/entities")
    public ResponseEntity<ApiResponse<Map<String, Object>>> list(@PathVariable String id,
                                                                 @RequestParam(required = false) String keyword,
                                                                 @RequestParam(required = false) String status,
                                                                 @RequestParam(required = false) String quality,
                                                                 @RequestParam(defaultValue = "1") int page,
                                                                 @RequestParam(defaultValue = "20") int size) {
        return wrap(() -> service.list(id, keyword, status, quality, page, size, CurrentActor.get()), null);
    }

    @PostMapping("/api/knowledge-bases/{id}/entities/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(@PathVariable String id, @RequestBody StatusRequest body) {
        return wrap(() -> service.setStatus(id, body == null ? null : body.ids(),
                body != null && !Boolean.FALSE.equals(body.enabled()), CurrentActor.get()), null);
    }

    @PostMapping("/api/knowledge-bases/{id}/entities/reextract")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reextract(@PathVariable String id) {
        return wrap(() -> service.reextract(id, CurrentActor.get()), "已开始重新提取");
    }

    @PutMapping("/api/knowledge-bases/{id}/entities/answer")
    public ResponseEntity<ApiResponse<Map<String, Object>>> answer(@PathVariable String id, @RequestBody SwitchRequest body) {
        return wrap(() -> service.setEntityAnswer(id, body == null || !Boolean.FALSE.equals(body.enabled()), CurrentActor.get()), null);
    }

    private static <T> ResponseEntity<ApiResponse<T>> wrap(Supplier<T> action, String message) {
        try {
            T data = action.get();
            return ResponseEntity.ok(message == null ? ApiResponse.ok(data) : ApiResponse.ok(message, data));
        } catch (IllegalStateException e) {
            boolean denied = e.getMessage() != null && e.getMessage().startsWith("权限不足");
            return ResponseEntity.status(denied ? HttpStatus.FORBIDDEN : HttpStatus.BAD_REQUEST).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }
}
