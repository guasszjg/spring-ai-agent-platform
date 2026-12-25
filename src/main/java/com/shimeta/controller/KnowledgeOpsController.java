package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.KnowledgeOpsService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.function.Supplier;

/** 知识运营看板（v2.2 E）：知识库「运营分析」和智能体「监测 → 知识运营」同一套口径 */
@RestController
public class KnowledgeOpsController {

    private final KnowledgeOpsService service;

    public KnowledgeOpsController(KnowledgeOpsService service) {
        this.service = service;
    }

    @GetMapping("/api/knowledge-bases/{id}/ops")
    public ResponseEntity<ApiResponse<Map<String, Object>>> kb(@PathVariable String id,
                                                               @RequestParam(required = false) Integer days,
                                                               @RequestParam(required = false) String channel,
                                                               @RequestParam(required = false) String agentId) {
        return wrap(() -> service.dashboard(new KnowledgeOpsService.Query(null, id, agentId, days, channel), CurrentActor.get()));
    }

    @GetMapping("/api/knowledge-bases/{id}/ops/list")
    public ResponseEntity<ApiResponse<com.shimeta.model.PageResult<Map<String, Object>>>> kbList(
            @PathVariable String id, @RequestParam String type,
            @RequestParam(required = false) Integer days, @RequestParam(required = false) String channel,
            @RequestParam(required = false) String agentId,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "10") int size) {
        return wrap(() -> service.listPage(new KnowledgeOpsService.Query(null, id, agentId, days, channel), type, page, size,
                CurrentActor.get()));
    }

    @GetMapping("/api/agents/{id}/ops/list")
    public ResponseEntity<ApiResponse<com.shimeta.model.PageResult<Map<String, Object>>>> agentList(
            @PathVariable String id, @RequestParam String type,
            @RequestParam(required = false) Integer days, @RequestParam(required = false) String channel,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "10") int size) {
        return wrap(() -> service.listPage(new KnowledgeOpsService.Query(id, null, null, days, channel), type, page, size,
                CurrentActor.get()));
    }

    @GetMapping("/api/agents/{id}/ops")
    public ResponseEntity<ApiResponse<Map<String, Object>>> agent(@PathVariable String id,
                                                                  @RequestParam(required = false) Integer days,
                                                                  @RequestParam(required = false) String channel) {
        return wrap(() -> service.dashboard(new KnowledgeOpsService.Query(id, null, null, days, channel), CurrentActor.get()));
    }

    private static <T> ResponseEntity<ApiResponse<T>> wrap(Supplier<T> action) {
        try {
            return ResponseEntity.ok(ApiResponse.ok(action.get()));
        } catch (IllegalStateException e) {
            boolean denied = e.getMessage() != null && e.getMessage().startsWith("权限不足");
            return ResponseEntity.status(denied ? HttpStatus.FORBIDDEN : HttpStatus.BAD_REQUEST).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }
}
