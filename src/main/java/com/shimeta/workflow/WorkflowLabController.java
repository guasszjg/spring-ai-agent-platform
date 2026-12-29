package com.shimeta.workflow;

import com.shimeta.model.ApiResponse;
import com.shimeta.security.CurrentActor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * v3.0.0 A 批技术验证接口：仅超级管理员，草稿只存在内存里（重启就没了）。
 * 正式的 /api/workflows 资源接口在 B 批实现后替换本类。
 */
@RestController
@RequestMapping("/api/workflow-lab")
public class WorkflowLabController {

    public record Draft(long revision, WorkflowDefinition definition) {
    }

    public record SaveRequest(Long revision, WorkflowDefinition definition) {
    }

    public record RunRequest(WorkflowDefinition definition, String message, Map<String, Object> inputs) {
    }

    private final WorkflowValidator validator;
    private final WorkflowExecutor executor;
    private Draft draft = new Draft(0, null);

    public WorkflowLabController(WorkflowValidator validator, WorkflowExecutor executor) {
        this.validator = validator;
        this.executor = executor;
    }

    @GetMapping("/draft")
    public synchronized ResponseEntity<ApiResponse<Draft>> draft() {
        return allowed(() -> ResponseEntity.ok(ApiResponse.ok(draft)));
    }

    /** 允许保存没连完的图；修订号过期返回 409 */
    @PutMapping("/draft")
    public synchronized ResponseEntity<ApiResponse<Draft>> save(@RequestBody SaveRequest request) {
        return allowed(() -> {
            WorkflowDefinition def = request.definition();
            if (def == null || def.nodes().size() > WorkflowValidator.MAX_NODES || def.edges().size() > 200) {
                return ResponseEntity.badRequest().body(ApiResponse.error("流程为空或超出大小限制"));
            }
            if (request.revision() == null || request.revision() != draft.revision()) {
                return ResponseEntity.status(HttpStatus.CONFLICT)
                        .body(ApiResponse.error("草稿已被别处修改，请重新加载"));
            }
            draft = new Draft(draft.revision() + 1, def);
            return ResponseEntity.ok(ApiResponse.ok("已保存", draft));
        });
    }

    @PostMapping("/validate")
    public ResponseEntity<ApiResponse<List<WorkflowValidator.Issue>>> validate(@RequestBody RunRequest request) {
        return allowed(() -> ResponseEntity.ok(ApiResponse.ok(validator.validate(request.definition()))));
    }

    @PostMapping("/run")
    public ResponseEntity<ApiResponse<WorkflowExecutor.Result>> run(@RequestBody RunRequest request) {
        return allowed(() -> {
            try {
                return ResponseEntity.ok(ApiResponse.ok(
                        executor.execute(request.definition(), request.message(), request.inputs())));
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
            }
        });
    }

    private static <T> ResponseEntity<ApiResponse<T>> allowed(Supplier<ResponseEntity<ApiResponse<T>>> action) {
        CurrentActor actor = CurrentActor.get();
        if (actor == null || !actor.isSuperAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：工作流还在验证阶段，仅超级管理员可用"));
        }
        return action.get();
    }
}
