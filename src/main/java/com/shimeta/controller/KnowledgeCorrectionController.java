package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.PageResult;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.KnowledgeCorrectionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.function.Supplier;

/** 从对话日志纠错（v2.2 D）：日志侧提交，知识库侧审核、撤销、复测 */
@RestController
public class KnowledgeCorrectionController {

    private final KnowledgeCorrectionService service;

    public KnowledgeCorrectionController(KnowledgeCorrectionService service) {
        this.service = service;
    }

    public record NoteRequest(String note) {
    }

    public record RevertRequest(Boolean force) {
    }

    @GetMapping("/api/agents/{id}/logs/{conversationId}/corrections")
    public ResponseEntity<ApiResponse<Map<String, Map<String, Object>>>> conversationStatus(@PathVariable String id,
                                                                                           @PathVariable String conversationId) {
        return wrap(() -> service.conversationStatus(id, conversationId, CurrentActor.get()), null);
    }

    @GetMapping("/api/agents/{id}/logs/{conversationId}/messages/{messageId}/correction-context")
    public ResponseEntity<ApiResponse<Map<String, Object>>> context(@PathVariable String id, @PathVariable String conversationId,
                                                                    @PathVariable String messageId) {
        return wrap(() -> service.context(id, conversationId, messageId, CurrentActor.get()), null);
    }

    @PostMapping("/api/agents/{id}/logs/{conversationId}/messages/{messageId}/corrections")
    public ResponseEntity<ApiResponse<Map<String, Object>>> create(@PathVariable String id, @PathVariable String conversationId,
                                                                   @PathVariable String messageId,
                                                                   @RequestBody KnowledgeCorrectionService.CreateRequest body) {
        return wrap(() -> service.create(id, conversationId, messageId, body, CurrentActor.get()), null);
    }

    @GetMapping("/api/knowledge-bases/{id}/corrections")
    public ResponseEntity<ApiResponse<PageResult<Map<String, Object>>>> list(@PathVariable String id,
                                                                            @RequestParam(required = false) String status,
                                                                            @RequestParam(defaultValue = "1") int page,
                                                                            @RequestParam(defaultValue = "10") int size) {
        return wrap(() -> service.list(id, status, page, size, CurrentActor.get()), null);
    }

    @GetMapping("/api/knowledge-bases/{id}/corrections/pending-count")
    public ResponseEntity<ApiResponse<Long>> pendingCount(@PathVariable String id) {
        return wrap(() -> service.pendingCount(id, CurrentActor.get()), null);
    }

    @PostMapping("/api/corrections/{cid}/approve")
    public ResponseEntity<ApiResponse<Map<String, Object>>> approve(@PathVariable String cid,
                                                                    @RequestBody(required = false) KnowledgeCorrectionService.ApproveRequest body) {
        return wrap(() -> service.approve(cid, body, CurrentActor.get()), "已生效");
    }

    @PostMapping("/api/corrections/{cid}/reject")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reject(@PathVariable String cid,
                                                                   @RequestBody(required = false) NoteRequest body) {
        return wrap(() -> service.reject(cid, body == null ? null : body.note(), CurrentActor.get()), "已驳回");
    }

    @PostMapping("/api/corrections/{cid}/revert")
    public ResponseEntity<ApiResponse<Map<String, Object>>> revert(@PathVariable String cid,
                                                                   @RequestBody(required = false) RevertRequest body) {
        try {
            return ResponseEntity.ok(ApiResponse.ok("已撤销",
                    service.revert(cid, body != null && Boolean.TRUE.equals(body.force()), CurrentActor.get())));
        } catch (KnowledgeCorrectionService.ChangedException e) {
            ApiResponse<Map<String, Object>> r = ApiResponse.error(e.getMessage());
            r.setData(Map.of("changed", true, "current", e.current()));
            return ResponseEntity.status(HttpStatus.CONFLICT).body(r);
        } catch (IllegalStateException e) {
            return error(e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/api/corrections/{cid}/reopen")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reopen(@PathVariable String cid) {
        return wrap(() -> service.reopen(cid, CurrentActor.get()), "已重新打开");
    }

    @PostMapping("/api/corrections/{cid}/retest")
    public ResponseEntity<ApiResponse<Map<String, Object>>> retest(@PathVariable String cid) {
        return wrap(() -> service.retest(cid, CurrentActor.get()), null);
    }

    private static <T> ResponseEntity<ApiResponse<T>> wrap(Supplier<T> action, String message) {
        try {
            T data = action.get();
            return ResponseEntity.ok(message == null ? ApiResponse.ok(data) : ApiResponse.ok(message, data));
        } catch (IllegalStateException e) {
            return error(e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    private static <T> ResponseEntity<ApiResponse<T>> error(IllegalStateException e) {
        boolean denied = e.getMessage() != null && e.getMessage().startsWith("权限不足");
        return ResponseEntity.status(denied ? HttpStatus.FORBIDDEN : HttpStatus.BAD_REQUEST).body(ApiResponse.error(e.getMessage()));
    }
}
