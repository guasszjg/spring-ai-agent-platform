package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.channel.PublishChannelService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 智能体第三方发布渠道管理接口（控制台，需要登录） */
@RestController
public class AgentPublishChannelController {

    private final PublishChannelService channelService;

    public AgentPublishChannelController(PublishChannelService channelService) {
        this.channelService = channelService;
    }

    @GetMapping("/api/agents/{agentId}/publish-channels")
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> list(
            @PathVariable String agentId,
            @RequestParam(required = false) String channelType,
            HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.ok(channelService.list(agentId, channelType, CurrentActor.get(), request)));
    }

    @GetMapping("/api/agents/{agentId}/publish-channels/summary")
    public ResponseEntity<ApiResponse<Map<String, Object>>> summary(@PathVariable String agentId) {
        return ResponseEntity.ok(ApiResponse.ok(channelService.summary(agentId, CurrentActor.get())));
    }

    @PostMapping("/api/agents/{agentId}/publish-channels")
    public ResponseEntity<ApiResponse<Map<String, Object>>> create(
            @PathVariable String agentId,
            @RequestBody PublishChannelService.ChannelRequest body,
            HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok("发布渠道已创建", channelService.create(agentId, body, CurrentActor.get(), request)));
    }

    @PutMapping("/api/agents/{agentId}/publish-channels/{channelId}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> update(
            @PathVariable String agentId,
            @PathVariable String channelId,
            @RequestBody PublishChannelService.ChannelRequest body,
            HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.ok("渠道配置已保存",
                channelService.update(agentId, channelId, body, CurrentActor.get(), request)));
    }

    @PostMapping("/api/agents/{agentId}/publish-channels/{channelId}/enable")
    public ResponseEntity<ApiResponse<Map<String, Object>>> enable(
            @PathVariable String agentId,
            @PathVariable String channelId,
            HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.ok("渠道已启用",
                channelService.setEnabled(agentId, channelId, true, CurrentActor.get(), request)));
    }

    @PostMapping("/api/agents/{agentId}/publish-channels/{channelId}/disable")
    public ResponseEntity<ApiResponse<Map<String, Object>>> disable(
            @PathVariable String agentId,
            @PathVariable String channelId,
            HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.ok("渠道已停用",
                channelService.setEnabled(agentId, channelId, false, CurrentActor.get(), request)));
    }

    @PostMapping("/api/agents/{agentId}/publish-channels/{channelId}/reset-code")
    public ResponseEntity<ApiResponse<Map<String, Object>>> resetCode(
            @PathVariable String agentId,
            @PathVariable String channelId,
            HttpServletRequest request) {
        return ResponseEntity.ok(ApiResponse.ok("已重置回调地址，旧地址立即失效",
                channelService.resetCode(agentId, channelId, CurrentActor.get(), request)));
    }

    @GetMapping("/api/agents/{agentId}/publish-channels/{channelId}/bridge-secret")
    public ResponseEntity<ApiResponse<Map<String, Object>>> bridgeSecret(
            @PathVariable String agentId,
            @PathVariable String channelId) {
        return ResponseEntity.ok(ApiResponse.ok(channelService.viewBridgeSecret(agentId, channelId, CurrentActor.get())));
    }

    @PostMapping("/api/agents/{agentId}/publish-channels/{channelId}/test")
    public ResponseEntity<ApiResponse<Map<String, Object>>> testConnection(
            @PathVariable String agentId,
            @PathVariable String channelId) {
        return ResponseEntity.ok(ApiResponse.ok(channelService.testConnection(agentId, channelId, CurrentActor.get())));
    }

    @DeleteMapping("/api/agents/{agentId}/publish-channels/{channelId}")
    public ResponseEntity<ApiResponse<Void>> delete(
            @PathVariable String agentId,
            @PathVariable String channelId) {
        channelService.delete(agentId, channelId, CurrentActor.get());
        return ResponseEntity.ok(ApiResponse.ok("发布渠道已删除", null));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiResponse<Void>> forbidden(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> badRequest(IllegalArgumentException e) {
        HttpStatus status = e.getMessage() != null && (e.getMessage().contains("不存在"))
                ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
        return ResponseEntity.status(status).body(ApiResponse.error(e.getMessage()));
    }
}
