package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.KnowledgeQaCandidate;
import com.shimeta.model.KnowledgeQaJob;
import com.shimeta.model.PageResult;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.QaExtractionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** 文档问答对提取：发起任务、查看进度、审核候选问答（通过后写入 FAQ） */
@RestController
@RequestMapping("/api/knowledge-bases/{id}")
public class QaExtractionController {

    private final QaExtractionService service;

    public QaExtractionController(QaExtractionService service) {
        this.service = service;
    }

    public record ReviewRequest(List<String> ids, String onDuplicate, String category) {
    }

    public record CandidateUpdate(String question, String answer, List<String> imageUrls) {
    }

    @GetMapping("/documents/{docId}/qa-extract/estimate")
    public ResponseEntity<ApiResponse<Map<String, Object>>> estimate(@PathVariable String id, @PathVariable String docId) {
        return wrap(() -> service.estimate(id, docId, CurrentActor.get()), null);
    }

    @PostMapping("/documents/{docId}/qa-extract")
    public ResponseEntity<ApiResponse<KnowledgeQaJob>> start(@PathVariable String id, @PathVariable String docId,
                                                             @RequestBody(required = false) QaExtractionService.StartRequest body) {
        return wrap(() -> service.start(id, docId, body, CurrentActor.get()), "已开始提取，完成后到「问答对审核」查看");
    }

    @GetMapping("/qa-jobs")
    public ResponseEntity<ApiResponse<List<KnowledgeQaJob>>> jobs(@PathVariable String id,
                                                                  @RequestParam(required = false) String documentId) {
        return wrap(() -> service.jobs(id, documentId, CurrentActor.get()), null);
    }

    @PostMapping("/qa-jobs/{jobId}/cancel")
    public ResponseEntity<ApiResponse<KnowledgeQaJob>> cancel(@PathVariable String id, @PathVariable String jobId) {
        return wrap(() -> service.cancel(id, jobId, CurrentActor.get()), "已停止提取");
    }

    @GetMapping("/qa-candidates")
    public ResponseEntity<ApiResponse<PageResult<Map<String, Object>>>> candidates(
            @PathVariable String id,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String documentId,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return wrap(() -> service.candidates(id, status, documentId, keyword, page, size, CurrentActor.get()), null);
    }

    @GetMapping("/qa-candidates/pending-ids")
    public ResponseEntity<ApiResponse<List<String>>> pendingIds(@PathVariable String id,
                                                                @RequestParam(required = false) String documentId,
                                                                @RequestParam(required = false) String keyword) {
        return wrap(() -> service.pendingIds(id, documentId, keyword, CurrentActor.get()), null);
    }

    @GetMapping("/qa-candidates/pending-count")
    public ResponseEntity<ApiResponse<Long>> pendingCount(@PathVariable String id) {
        return wrap(() -> service.pendingCount(id, CurrentActor.get()), null);
    }

    @PutMapping("/qa-candidates/{candidateId}")
    public ResponseEntity<ApiResponse<KnowledgeQaCandidate>> update(@PathVariable String id, @PathVariable String candidateId,
                                                                    @RequestBody CandidateUpdate body) {
        return wrap(() -> service.update(id, candidateId, body == null ? null : body.question(),
                body == null ? null : body.answer(), body == null ? null : body.imageUrls(), CurrentActor.get()), "已保存");
    }

    @PostMapping("/qa-candidates/approve")
    public ResponseEntity<ApiResponse<Map<String, Object>>> approve(@PathVariable String id, @RequestBody ReviewRequest body) {
        return wrap(() -> service.approve(id, body == null ? null : body.ids(), body == null ? null : body.onDuplicate(),
                body == null ? null : body.category(), CurrentActor.get()), null);
    }

    @PostMapping("/qa-candidates/reject")
    public ResponseEntity<ApiResponse<Integer>> reject(@PathVariable String id, @RequestBody ReviewRequest body) {
        return wrap(() -> service.reject(id, body == null ? null : body.ids(), CurrentActor.get()), "已丢弃");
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
