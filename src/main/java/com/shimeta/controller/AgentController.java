package com.shimeta.controller;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversation;
import com.shimeta.model.AgentMonitorStats;
import com.shimeta.model.AgentStatus;
import com.shimeta.model.AgentStatusRequest;
import com.shimeta.model.ApiResponse;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.ChatResponse;
import com.shimeta.model.ConversationDetail;
import com.shimeta.model.LoginResponse;
import com.shimeta.model.PageResult;
import com.shimeta.config.SessionAuthInterceptor;
import com.shimeta.model.UserRole;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.AgentConversationService;
import com.shimeta.service.AgentService;
import com.shimeta.service.AiChatService;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URI;

@RestController
@RequestMapping("/api/agents")
public class AgentController {

    private final AgentService agentService;
    private final AiChatService aiChatService;
    private final AgentConversationService conversationService;
    private final com.shimeta.service.ResourceAuthorizationService authService;
    private final com.shimeta.service.OpenApiKeyService openApiKeyService;
    private final com.shimeta.service.AgentChatStreamService chatStreamService;

    public AgentController(AgentService agentService, AiChatService aiChatService,
                           AgentConversationService conversationService,
                           com.shimeta.service.ResourceAuthorizationService authService,
                           com.shimeta.service.OpenApiKeyService openApiKeyService,
                           com.shimeta.service.AgentChatStreamService chatStreamService) {
        this.chatStreamService = chatStreamService;
        this.agentService = agentService;
        this.aiChatService = aiChatService;
        this.conversationService = conversationService;
        this.authService = authService;
        this.openApiKeyService = openApiKeyService;
    }

    @GetMapping
    public ResponseEntity<ApiResponse<PageResult<Agent>>> listAgents(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) AgentStatus status,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String ownerId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "6") int size) {
        PageResult<Agent> result = agentService.searchAgents(keyword, category, status, scope, ownerId, CurrentActor.get(), page, size);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<Agent>> getAgent(@PathVariable String id) {
        return agentService.getById(id)
                .map(agent -> {
                    CurrentActor actor = CurrentActor.get();
                    if (!authService.canViewAgent(actor, agent)) {
                        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                                .<ApiResponse<Agent>>body(ApiResponse.error("权限不足：无法访问该智能体"));
                    }
                    return ResponseEntity.ok(ApiResponse.ok(agent));
                })
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(ApiResponse.error("未找到指定的智能体: " + id)));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<Agent>> createAgent(@RequestBody Agent agent) {
        CurrentActor actor = CurrentActor.get();
        if (actor != null && actor.getRole() == UserRole.VIEWER) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("只读观察员无权创建智能体资产"));
        }
        if (agent.getName() == null || agent.getName().trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("智能体名称不能为空"));
        }
        if (agent.getCategory() == null || agent.getCategory().trim().isEmpty()) {
            agent.setCategory("通用智能");
        }
        try {
            Agent created = agentService.create(agent, actor);
            URI location = ServletUriComponentsBuilder.fromCurrentRequest()
                    .path("/{id}")
                    .buildAndExpand(created.getId())
                    .toUri();
            return ResponseEntity.created(location).body(ApiResponse.ok("智能体创建成功", created));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    private com.shimeta.service.tool.ToolProfilePrewarmer toolProfilePrewarmer;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setToolProfilePrewarmer(com.shimeta.service.tool.ToolProfilePrewarmer toolProfilePrewarmer) {
        this.toolProfilePrewarmer = toolProfilePrewarmer;
    }

    @PutMapping("/{id}")
    public ResponseEntity<ApiResponse<Agent>> updateAgent(@PathVariable String id, @RequestBody Agent agent) {
        try {
            Agent updated = agentService.update(id, agent, CurrentActor.get());
            if (toolProfilePrewarmer != null) {
                toolProfilePrewarmer.warmSoon(updated);
            }
            return ResponseEntity.ok(ApiResponse.ok("智能体配置已成功更新", updated));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            String message = e.getMessage();
            HttpStatus status = message != null && message.startsWith("智能体不存在") ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
            return ResponseEntity.status(status).body(ApiResponse.error(message));
        }
    }

    @PatchMapping("/{id}/status")
    public ResponseEntity<ApiResponse<Agent>> updateStatus(@PathVariable String id, @RequestBody AgentStatusRequest request) {
        try {
            Agent updated = agentService.updateStatus(id, request.getStatus(), CurrentActor.get());
            return ResponseEntity.ok(ApiResponse.ok("智能体状态已变更", updated));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            String message = e.getMessage();
            HttpStatus status = message != null && message.contains("不存在") ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
            return ResponseEntity.status(status).body(ApiResponse.error(message));
        }
    }

    /** 打开 / 关闭「允许接口覆盖提示词」：{"enabled": true} */
    @PatchMapping("/{id}/api-prompt-override")
    public ResponseEntity<ApiResponse<Agent>> updateApiPromptOverride(@PathVariable String id,
                                                                     @RequestBody java.util.Map<String, Object> body) {
        Object enabled = body == null ? null : body.get("enabled");
        if (!(enabled instanceof Boolean flag)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("enabled 必须是 true 或 false"));
        }
        try {
            Agent updated = agentService.updateApiPromptOverride(id, flag, CurrentActor.get());
            return ResponseEntity.ok(ApiResponse.ok(flag ? "已允许接口覆盖提示词" : "已关闭接口覆盖提示词", updated));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    /** 按需看图（M3）：{"enabled": true, "daily_limit": 200} */
    @PatchMapping("/{id}/vision-answer")
    public ResponseEntity<ApiResponse<Agent>> updateVisionAnswer(@PathVariable String id,
                                                                 @RequestBody java.util.Map<String, Object> body) {
        Object enabled = body == null ? null : body.get("enabled");
        if (!(enabled instanceof Boolean flag)) {
            return ResponseEntity.badRequest().body(ApiResponse.error("enabled 必须是 true 或 false"));
        }
        Object limit = body.get("daily_limit") != null ? body.get("daily_limit") : body.get("dailyLimit");
        try {
            Agent updated = agentService.updateVisionAnswer(id, flag, limit instanceof Number n ? n.intValue() : null, CurrentActor.get());
            return ResponseEntity.ok(ApiResponse.ok(flag ? "已开启按需看图" : "已关闭按需看图", updated));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/{id}/regenerate-api-key")
    public ResponseEntity<ApiResponse<java.util.Map<String, Object>>> regenerateApiKey(@PathVariable String id) {
        return agentService.getById(id).map(agent -> {
            CurrentActor actor = CurrentActor.get();
            if (!authService.canManageAgent(actor, agent)) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN)
                        .<ApiResponse<java.util.Map<String, Object>>>body(ApiResponse.error("权限不足：无法重置他人智能体的 API Key"));
            }
            try {
                java.util.Map<String, Object> result = openApiKeyService.rotateOrIssueForAgent(agent, actor, 24);
                String message = "ROTATED".equals(result.get("mode"))
                        ? "已轮换凭证：新 Key 立即生效，旧 Key 24 小时后失效。明文仅显示一次"
                        : "已签发新的开放凭证，明文仅显示一次";
                return ResponseEntity.ok(ApiResponse.ok(message, result));
            } catch (IllegalArgumentException | IllegalStateException e) {
                return ResponseEntity.badRequest().<ApiResponse<java.util.Map<String, Object>>>body(ApiResponse.error(e.getMessage()));
            }
        }).orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(ApiResponse.error("未找到指定的智能体: " + id)));
    }

    /** 能调用该智能体的开放凭证（专属 + 不限智能体），只含当前用户可见的凭证 */
    @GetMapping("/{id}/credentials")
    public ResponseEntity<ApiResponse<java.util.List<java.util.Map<String, Object>>>> credentials(@PathVariable String id) {
        CurrentActor actor = CurrentActor.get();
        return agentService.getById(id)
                .filter(agent -> authService.canViewAgent(actor, agent))
                .map(agent -> ResponseEntity.ok(ApiResponse.ok(openApiKeyService.credentialsForAgent(agent, actor))))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(ApiResponse.error("未找到指定的智能体: " + id)));
    }

    @PostMapping("/{id}/copy")
    public ResponseEntity<ApiResponse<Agent>> copyAgent(@PathVariable String id) {
        try {
            Agent cloned = agentService.copyAgent(id, CurrentActor.get());
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(ApiResponse.ok("已成功将智能体复制为您的专属资产", cloned));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteAgent(@PathVariable String id) {
        try {
            boolean removed = agentService.delete(id, CurrentActor.get());
            if (removed) {
                return ResponseEntity.ok(ApiResponse.ok("智能体已成功删除", null));
            }
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("删除失败，未找到该智能体"));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        }
    }

    /**
     * 调试页流式对话：以 SSE 推送 message（answer 为一段文字）、message_end（完整回复与统计）、error 事件。
     * 参数校验失败时直接返回 JSON。
     */
    @PostMapping(value = "/{id}/messages/stream", produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    public Object chatStream(@PathVariable String id, @RequestBody ChatRequest request, HttpSession session) {
        if (request.getMessage() == null || request.getMessage().trim().isEmpty()) {
            return ResponseEntity.badRequest().contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .body(ApiResponse.error("发送内容不能为空"));
        }
        request.setAgentId(id);
        if (request.getAccount() == null || request.getAccount().isBlank()) {
            LoginResponse user = (LoginResponse) session.getAttribute(SessionAuthInterceptor.SESSION_USER);
            if (user != null && user.getUsername() != null) {
                request.setAccount(user.getUsername());
            }
        }
        return chatStreamService.stream(request, CurrentActor.get());
    }

    /** 试路由：预览一个问题在当前（或草稿）工具加载设置下会加载哪些工具；不调用对话模型、不执行工具 */
    @PostMapping("/{id}/tool-route/preview")
    public ResponseEntity<ApiResponse<java.util.Map<String, Object>>> previewToolRoute(@PathVariable String id,
                                                                                    @RequestBody java.util.Map<String, Object> body) {
        Agent agent = agentService.getById(id).orElse(null);
        if (agent == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("未找到指定的智能体: " + id));
        }
        if (!authService.canManageAgent(CurrentActor.get(), agent)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("权限不足：只有能编辑该智能体的人可以试路由"));
        }
        String message = body.get("message") == null ? "" : String.valueOf(body.get("message")).strip();
        if (message.isEmpty() || message.length() > 500) {
            return ResponseEntity.badRequest().body(ApiResponse.error("请输入 1～500 字的问题"));
        }
        java.util.List<String> tools = null;
        if (body.get("enabledTools") instanceof java.util.List<?> list) {
            tools = list.stream().filter(java.util.Objects::nonNull).map(String::valueOf).toList();
        }
        Object draft = body.get("toolLoading");
        String draftJson;
        try {
            draftJson = draft == null ? null : draft instanceof String s ? s
                    : new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(draft);
            if (draftJson != null) {
                com.shimeta.service.tool.ToolLoadingConfig.validate(draftJson);
            }
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(ApiResponse.error("工具加载设置格式不对"));
        }
        return ResponseEntity.ok(ApiResponse.ok(aiChatService.previewToolRoute(agent, message, tools, draftJson)));
    }

    @PostMapping("/{id}/messages")
    public ResponseEntity<ApiResponse<ChatResponse>> chat(@PathVariable String id,
                                                          @RequestBody ChatRequest request,
                                                          HttpSession session) {
        if (request.getMessage() == null || request.getMessage().trim().isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("发送内容不能为空"));
        }
        request.setAgentId(id);
        if (request.getAccount() == null || request.getAccount().isBlank()) {
            LoginResponse user = (LoginResponse) session.getAttribute(SessionAuthInterceptor.SESSION_USER);
            if (user != null && user.getUsername() != null) {
                request.setAccount(user.getUsername());
            }
        }
        try {
            ChatResponse response = aiChatService.chat(request);
            return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(response));
        } catch (AiChatService.ModelCallException e) {
            // 模型 / 通道失败属于上游错误，不是权限问题
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(ApiResponse.error("当前无法完成模型调用，请检查模型网关配置或稍后重试"));
        }
    }

    @GetMapping("/{id}/logs")
    public ResponseEntity<ApiResponse<PageResult<AgentConversation>>> listLogs(
            @PathVariable String id,
            @RequestParam(defaultValue = "7days") String range,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "createdAt") String sort,
            @RequestParam(defaultValue = "desc") String order,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        Agent agent = agentService.getById(id).orElse(null);
        if (agent == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("未找到指定的智能体: " + id));
        }
        CurrentActor actor = CurrentActor.get();
        if (!authService.canViewAgent(actor, agent)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("权限不足：无法访问该智能体的会话日志"));
        }
        return ResponseEntity.ok(ApiResponse.ok(
                conversationService.listLogs(agent, actor, range, keyword, sort, order, page, size)));
    }

    @GetMapping("/{id}/logs/{conversationId}")
    public ResponseEntity<ApiResponse<ConversationDetail>> getLogDetail(@PathVariable String id,
                                                                        @PathVariable String conversationId) {
        Agent agent = agentService.getById(id).orElse(null);
        if (agent == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("未找到指定智能体"));
        }
        CurrentActor actor = CurrentActor.get();
        if (!authService.canViewAgent(actor, agent)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("权限不足：无法访问该智能体的会话日志"));
        }
        try {
            return conversationService.getDetail(agent, actor, conversationId)
                    .map(detail -> ResponseEntity.ok(ApiResponse.ok(detail)))
                    .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                            .body(ApiResponse.error("未找到指定会话日志")));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        }
    }

    @GetMapping("/{id}/monitor")
    public ResponseEntity<ApiResponse<AgentMonitorStats>> monitor(
            @PathVariable String id,
            @RequestParam(defaultValue = "7days") String range) {
        try {
            return ResponseEntity.ok(ApiResponse.ok(agentService.getAgentMonitor(id, range)));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }
}
