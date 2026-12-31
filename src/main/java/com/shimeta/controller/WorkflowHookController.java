package com.shimeta.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.ApiResponse;
import com.shimeta.security.ratelimit.RateLimiter;
import com.shimeta.service.OpenApiKeyService;
import com.shimeta.service.WorkflowTriggerService;
import com.shimeta.workflow.WorkflowException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 工作流 Webhook 触发。地址里的随机串就是凭证；收到后排队执行，马上返回 */
@RestController
public class WorkflowHookController {

    private static final int MAX_BODY = 20_000;
    private static final int PER_MINUTE = 30;

    private final WorkflowTriggerService triggers;
    private final RateLimiter rateLimiter;
    private final ObjectMapper json = new ObjectMapper();

    public WorkflowHookController(WorkflowTriggerService triggers, RateLimiter rateLimiter) {
        this.triggers = triggers;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/webhooks/workflows/{token}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> fire(@PathVariable String token,
                                                                 @RequestBody(required = false) String body) {
        if (!rateLimiter.tryConsume("wf-hook:" + OpenApiKeyService.sha256(token), 1, PER_MINUTE).allowed()) {
            return fail(HttpStatus.TOO_MANY_REQUESTS, "调用太频繁");
        }
        Map<String, Object> fields = Map.of();
        if (body != null && !body.isBlank()) {
            if (body.length() > MAX_BODY) {
                return fail(HttpStatus.PAYLOAD_TOO_LARGE, "请求体太大");
            }
            try {
                fields = json.readValue(body, new TypeReference<>() {
                });
            } catch (Exception e) {
                return fail(HttpStatus.BAD_REQUEST, "请求体要是 JSON 对象");
            }
        }
        try {
            String taskId = triggers.fire(token, fields);
            if (taskId == null) {
                return fail(HttpStatus.NOT_FOUND, "地址无效或触发器已停用");
            }
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok("已开始执行", Map.of("task_id", taskId)));
        } catch (WorkflowException e) {
            return fail((HttpStatus) e.status(), e.getMessage());
        }
    }

    private static ResponseEntity<ApiResponse<Map<String, Object>>> fail(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(ApiResponse.error(message));
    }
}
