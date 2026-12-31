package com.shimeta.controller;

import com.shimeta.model.OpenWorkflowRequest;
import com.shimeta.service.OpenWorkflowService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 工作流开放接口。鉴权、限流、配额、幂等由 /open/v1 的过滤器统一处理 */
@RestController
@RequestMapping("/open/v1/workflows/{id}")
public class OpenWorkflowController {

    private final OpenWorkflowService service;

    public OpenWorkflowController(OpenWorkflowService service) {
        this.service = service;
    }

    @PostMapping(value = "/messages", produces = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_EVENT_STREAM_VALUE})
    public Object send(@PathVariable String id, @RequestBody OpenWorkflowRequest request, HttpServletRequest http) {
        return service.send(id, request, http);
    }

    public record FeedbackRequest(String rating, String comment, String user) {
    }

    @PostMapping("/messages/{messageId}/feedback")
    public Object feedback(@PathVariable String id, @PathVariable String messageId,
                           @RequestBody FeedbackRequest request) {
        return service.feedback(id, messageId, request.rating(), request.comment(), request.user());
    }

    public record RunRequest(String message, java.util.Map<String, Object> inputs,
                             @com.fasterxml.jackson.annotation.JsonProperty("response_mode") String responseMode) {
    }

    public record BatchRequest(java.util.List<com.shimeta.service.WorkflowTaskService.Item> items) {
    }

    @PostMapping("/runs")
    public Object run(@PathVariable String id, @RequestBody RunRequest request) {
        return service.task(id, new com.shimeta.service.WorkflowTaskService.Item(request.message(), request.inputs()),
                request.responseMode());
    }

    @GetMapping("/runs/{runId}")
    public Object runResult(@PathVariable String id, @PathVariable String runId) {
        return service.taskResult(id, runId);
    }

    @PostMapping("/runs/batch")
    public Object batch(@PathVariable String id, @RequestBody BatchRequest request) {
        return service.batch(id, request.items());
    }

    @GetMapping("/runs/batch/{batchId}")
    public Object batchResult(@PathVariable String id, @PathVariable String batchId) {
        return service.batchResult(id, batchId);
    }

    @GetMapping
    public Object info(@PathVariable String id) {
        return service.info(id);
    }

    @GetMapping("/conversations")
    public Object conversations(@PathVariable String id, @RequestParam(required = false) String user) {
        return service.conversations(id, user);
    }

    @GetMapping("/conversations/{conversationId}/messages")
    public Object messages(@PathVariable String id, @PathVariable String conversationId) {
        return service.messages(id, conversationId);
    }

    @DeleteMapping("/conversations/{conversationId}")
    public Object delete(@PathVariable String id, @PathVariable String conversationId) {
        return service.delete(id, conversationId);
    }
}
