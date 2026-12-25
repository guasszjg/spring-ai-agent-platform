package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.KnowledgeGenJob;
import com.shimeta.model.PageResult;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.AliasGenService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** AI 生成 FAQ 相似问法（v2.1.0 C）：估算、发起、进度、停止、审核（通过后写成别名） */
@RestController
@RequestMapping("/api/knowledge-bases/{id}/alias-gen")
public class AliasGenController {

    private final AliasGenService service;

    public AliasGenController(AliasGenService service) {
        this.service = service;
    }

    public record SuggestRequest(String faqId, String question, String answer, Integer count) {
    }

    public record ApproveRequest(List<AliasGenService.ApproveItem> items, Boolean confirmChanged) {
    }

    public record IdsRequest(List<String> ids) {
    }

    @PostMapping("/estimate")
    public ResponseEntity<ApiResponse<Map<String, Object>>> estimate(@PathVariable String id,
                                                                     @RequestBody(required = false) AliasGenService.Selection body) {
        return wrap(() -> service.estimate(id, body, CurrentActor.get()), null);
    }

    @PostMapping
    public ResponseEntity<ApiResponse<KnowledgeGenJob>> start(@PathVariable String id,
                                                              @RequestBody(required = false) AliasGenService.Selection body) {
        return wrap(() -> service.start(id, body, CurrentActor.get()), "已开始生成，完成后到「知识审核 → FAQ 相似问法」确认");
    }

    @PostMapping("/suggest")
    public ResponseEntity<ApiResponse<List<String>>> suggest(@PathVariable String id, @RequestBody SuggestRequest body) {
        return wrap(() -> service.suggest(id, body == null ? null : body.faqId(), body == null ? null : body.question(),
                body == null ? null : body.answer(), body == null ? null : body.count(), CurrentActor.get()), null);
    }

    @GetMapping("/jobs")
    public ResponseEntity<ApiResponse<List<KnowledgeGenJob>>> jobs(@PathVariable String id) {
        return wrap(() -> service.jobs(id, CurrentActor.get()), null);
    }

    @PostMapping("/jobs/{jobId}/cancel")
    public ResponseEntity<ApiResponse<KnowledgeGenJob>> cancel(@PathVariable String id, @PathVariable String jobId) {
        return wrap(() -> service.cancel(id, jobId, CurrentActor.get()), "已停止生成");
    }

    @GetMapping("/pending-count")
    public ResponseEntity<ApiResponse<Long>> pendingCount(@PathVariable String id) {
        return wrap(() -> service.pendingCount(id, CurrentActor.get()), null);
    }

    @GetMapping("/review")
    public ResponseEntity<ApiResponse<PageResult<Map<String, Object>>>> review(@PathVariable String id,
                                                                              @RequestParam(required = false) String status,
                                                                              @RequestParam(defaultValue = "1") int page,
                                                                              @RequestParam(defaultValue = "10") int size) {
        return wrap(() -> service.review(id, status, page, size, CurrentActor.get()), null);
    }

    @PostMapping("/approve")
    public ResponseEntity<ApiResponse<Map<String, Object>>> approve(@PathVariable String id, @RequestBody ApproveRequest body) {
        return wrap(() -> service.approve(id, body == null ? null : body.items(),
                body != null && Boolean.TRUE.equals(body.confirmChanged()), CurrentActor.get()), null);
    }

    public record BatchRequest(String after, Integer limit) {
    }

    /** body 为空时一次全部通过；有 limit 时分批（after 是上一批返回的 cursor） */
    @PostMapping("/approve-all")
    public ResponseEntity<ApiResponse<Map<String, Object>>> approveAll(@PathVariable String id,
                                                                       @RequestBody(required = false) BatchRequest body) {
        if (body != null && body.limit() != null) {
            return wrap(() -> service.approveAllBatch(id, body.after(), body.limit(), CurrentActor.get()), null);
        }
        return wrap(() -> service.approveAll(id, CurrentActor.get()), null);
    }

    @PostMapping("/discard")
    public ResponseEntity<ApiResponse<Integer>> discard(@PathVariable String id, @RequestBody IdsRequest body) {
        return wrap(() -> service.discard(id, body == null ? null : body.ids(), CurrentActor.get()), "已丢弃");
    }

    /** 权限不足返回 403；模型调用失败等其他运行时错误按 400 返回原因 */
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
