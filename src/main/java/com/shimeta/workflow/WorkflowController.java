package com.shimeta.workflow;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.PageResult;
import com.shimeta.security.CurrentActor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class WorkflowController {

    public record CreateRequest(String name, String description, String template) {
    }

    public record UpdateRequest(String name, String description, String status) {
    }

    public record DraftRequest(Long revision, WorkflowDefinition definition) {
    }

    public record RunRequest(WorkflowDefinition definition, String message, Map<String, Object> inputs, String agentId,
                             Boolean realTools) {
    }

    public record PublishRequest(Long revision, String note) {
    }

    public record CreateAgentRequest(String sourceAgentId, String versionId, String name) {
    }

    public record SwitchRequest(String versionId, Long revision, String reason) {
    }

    private final WorkflowService service;
    private final WorkflowValidator validator;
    private final com.shimeta.service.WorkflowChatService runtime;

    public WorkflowController(WorkflowService service, WorkflowValidator validator,
                              com.shimeta.service.WorkflowChatService runtime) {
        this.service = service;
        this.validator = validator;
        this.runtime = runtime;
    }

    @GetMapping("/workflows")
    public ApiResponse<PageResult<WorkflowService.Summary>> list(@RequestParam(required = false) String keyword,
                                                                 @RequestParam(required = false) String status,
                                                                 @RequestParam(defaultValue = "1") int page,
                                                                 @RequestParam(defaultValue = "10") int size) {
        return ApiResponse.ok(service.list(CurrentActor.get(), keyword, status, page, size));
    }

    @PostMapping("/workflows")
    public ApiResponse<WorkflowService.Detail> create(@RequestBody CreateRequest request) {
        return ApiResponse.ok(service.create(CurrentActor.get(), request.name(), request.description(), request.template()));
    }

    @GetMapping("/workflows/{id}")
    public ApiResponse<WorkflowService.Detail> detail(@PathVariable String id) {
        return ApiResponse.ok(service.detail(CurrentActor.get(), id));
    }

    @PatchMapping("/workflows/{id}")
    public ApiResponse<WorkflowService.Detail> update(@PathVariable String id, @RequestBody UpdateRequest request) {
        return ApiResponse.ok(service.update(CurrentActor.get(), id, request.name(), request.description(), request.status()));
    }

    @PostMapping("/workflows/{id}/copy")
    public ApiResponse<WorkflowService.Detail> copy(@PathVariable String id) {
        return ApiResponse.ok(service.copy(CurrentActor.get(), id));
    }

    @PutMapping("/workflows/{id}/draft")
    public ApiResponse<WorkflowService.Detail> saveDraft(@PathVariable String id, @RequestBody DraftRequest request) {
        return ApiResponse.ok(service.saveDraft(CurrentActor.get(), id, request.revision(), request.definition()));
    }

    @PostMapping("/workflows/{id}/validate")
    public ApiResponse<List<WorkflowValidator.Issue>> validate(@PathVariable String id, @RequestBody RunRequest request) {
        service.detail(CurrentActor.get(), id);
        return ApiResponse.ok(validator.validate(request.definition()));
    }

    /** 试运行页面上的图，不写会话、不计统计；带 agentId 时真实查知识库、调用模型 */
    @PostMapping("/workflows/{id}/debug-runs")
    public ApiResponse<WorkflowExecutor.Result> debugRun(@PathVariable String id, @RequestBody RunRequest request) {
        service.detail(CurrentActor.get(), id);
        return ApiResponse.ok(runtime.debug(CurrentActor.get(), request.definition(), request.message(), request.inputs(),
                request.agentId(), Boolean.TRUE.equals(request.realTools())));
    }

    @PostMapping("/workflows/{id}/versions")
    public ApiResponse<WorkflowService.VersionInfo> publish(@PathVariable String id, @RequestBody PublishRequest request) {
        return ApiResponse.ok(service.publish(CurrentActor.get(), id, request.revision(), request.note()));
    }

    @GetMapping("/workflows/{id}/versions")
    public ApiResponse<List<WorkflowService.VersionInfo>> versions(@PathVariable String id) {
        return ApiResponse.ok(service.versions(CurrentActor.get(), id));
    }

    @GetMapping("/workflows/{id}/bindings")
    public ApiResponse<List<WorkflowService.BindingInfo>> bindings(@PathVariable String id) {
        return ApiResponse.ok(service.bindings(CurrentActor.get(), id));
    }

    @PostMapping("/workflows/{id}/agents")
    public ApiResponse<WorkflowService.BindingInfo> createAgent(@PathVariable String id,
                                                                @RequestBody CreateAgentRequest request) {
        return ApiResponse.ok(service.createWorkflowAgent(CurrentActor.get(), id, request.sourceAgentId(),
                request.versionId(), request.name()));
    }

    @GetMapping("/agents/{agentId}/workflow-binding")
    public ApiResponse<WorkflowService.BindingInfo> agentBinding(@PathVariable String agentId) {
        return ApiResponse.ok(service.agentBinding(CurrentActor.get(), agentId));
    }

    @PutMapping("/agents/{agentId}/workflow-binding")
    public ApiResponse<WorkflowService.BindingInfo> switchVersion(@PathVariable String agentId,
                                                                  @RequestBody SwitchRequest request) {
        return ApiResponse.ok(service.switchVersion(CurrentActor.get(), agentId, request.versionId(),
                request.revision(), request.reason()));
    }

    @ExceptionHandler(WorkflowException.class)
    public ResponseEntity<ApiResponse<Void>> handle(WorkflowException e) {
        return ResponseEntity.status(e.status()).body(ApiResponse.error(e.getMessage()));
    }

    /** 试运行的输入不对 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> handle(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
    }

    /** 复制智能体时的权限不足 */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<ApiResponse<Void>> handle(IllegalStateException e) {
        return ResponseEntity.status(403).body(ApiResponse.error(e.getMessage()));
    }
}
