package com.shimeta.workflow;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.PageResult;
import com.shimeta.security.CurrentActor;
import com.shimeta.security.audit.AuditedAction;
import com.shimeta.service.AuditRecorder;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class WorkflowController {

    public record CreateRequest(String name, String description, String template, String icon) {
    }

    public record UpdateRequest(String name, String description, String status, String icon) {
    }

    public record DraftRequest(Long revision, WorkflowDefinition definition) {
    }

    public record RunRequest(WorkflowDefinition definition, String message, Map<String, Object> inputs,
                             Boolean realTools, String session, List<com.shimeta.model.ChatMessage> history,
                             Boolean trace) {
    }

    public record NodeRunRequest(WorkflowDefinition definition, String nodeId, String message,
                                 Map<String, Object> inputs, Map<String, Object> variables,
                                 Boolean realTools, String session) {
    }

    public record UseTemplateRequest(String name, String icon, Map<String, Object> values) {
    }

    public record SaveTemplateRequest(String name, String description, String category) {
    }

    public record PublishRequest(Long revision, String note) {
    }

    public record ReleaseRequest(String versionId, Long revision, String reason) {
    }

    private final WorkflowService service;
    private final WorkflowValidator validator;
    private final com.shimeta.service.WorkflowChatService runtime;
    private final AuditRecorder audit;
    private final WorkflowResources resources;
    private final WorkflowTemplates templates;

    private final WorkflowRunService runLog;

    private final com.shimeta.service.share.ShareLinkService shareLinks;

    private final com.shimeta.service.channel.PublishChannelService publishChannels;

    private final WorkflowEnvService envs;

    public WorkflowController(WorkflowEnvService envs, com.shimeta.service.channel.PublishChannelService publishChannels,
                              com.shimeta.service.share.ShareLinkService shareLinks, WorkflowRunService runLog, WorkflowService service, WorkflowValidator validator,
                              com.shimeta.service.WorkflowChatService runtime, AuditRecorder audit,
                              WorkflowResources resources, WorkflowTemplates templates) {
        this.runLog = runLog;
        this.shareLinks = shareLinks;
        this.publishChannels = publishChannels;
        this.envs = envs;
        this.templates = templates;
        this.resources = resources;
        this.service = service;
        this.validator = validator;
        this.runtime = runtime;
        this.audit = audit;
    }

    /** 新建类操作的资源号在结果里，切面拿不到，这里自己记 */
    private void audit(String action, String resourceType, String resourceId, String risk, String detail) {
        audit.record(action, resourceType, resourceId, "SUCCESS", null, risk, detail);
    }

    @GetMapping("/workflows")
    public ApiResponse<PageResult<WorkflowService.Summary>> list(@RequestParam(required = false) String keyword,
                                                                 @RequestParam(required = false) String status,
                                                                 @RequestParam(defaultValue = "1") int page,
                                                                 @RequestParam(defaultValue = "10") int size) {
        return ApiResponse.ok(service.list(CurrentActor.get(), keyword, status, page, size));
    }

    @GetMapping("/workflows/stats")
    public ApiResponse<WorkflowService.Stats> stats() {
        return ApiResponse.ok(service.stats(CurrentActor.get()));
    }

    /** 节点可选的知识库、模型通道和工具 */
    @GetMapping("/workflows/resources")
    public ApiResponse<Map<String, Object>> resources(@RequestParam(required = false) String workflowId) {
        CurrentActor actor = CurrentActor.get();
        if (actor == null || actor.isViewer()) {
            throw new WorkflowException(org.springframework.http.HttpStatus.FORBIDDEN, "权限不足：只读账号不能使用工作流");
        }
        // 协作者编辑别人的工作流时，可选的知识库是负责人的
        if (workflowId != null && !workflowId.isBlank()) {
            actor = service.resourceActor(actor, workflowId);
        }
        return ApiResponse.ok(Map.of("knowledgeBases", resources.knowledgeOptions(actor),
                "models", resources.modelOptions(), "tools", runtime.toolOptions(),
                "workflows", resources.workflowOptions(actor), "agents", resources.agentOptions(actor)));
    }

    @GetMapping("/workflows/templates")
    public ApiResponse<List<WorkflowTemplates.View>> templates() {
        return ApiResponse.ok(templates.list(CurrentActor.get()));
    }

    @PostMapping("/workflows/templates/{templateId}/create")
    public ApiResponse<WorkflowService.Detail> useTemplate(@PathVariable String templateId,
                                                           @RequestBody UseTemplateRequest request) {
        WorkflowService.Detail created = templates.use(CurrentActor.get(), templateId, request.name(), request.icon(),
                request.values());
        audit("workflow.create", "WORKFLOW", created.id(), "LOW", "template:" + templateId);
        return ApiResponse.ok(created);
    }

    @AuditedAction(action = "workflow.template.delete", resourceType = "WORKFLOW_TEMPLATE")
    @DeleteMapping("/workflows/templates/{templateId}")
    public ApiResponse<Void> deleteTemplate(@PathVariable String templateId) {
        templates.delete(CurrentActor.get(), templateId);
        return ApiResponse.ok(null);
    }

    @PostMapping("/workflows/{id}/template")
    public ApiResponse<WorkflowTemplates.View> saveTemplate(@PathVariable String id,
                                                            @RequestBody SaveTemplateRequest request) {
        WorkflowTemplates.View saved = templates.save(CurrentActor.get(), id, request.name(), request.description(),
                request.category());
        audit("workflow.template.save", "WORKFLOW_TEMPLATE", saved.id(), "LOW", "from:" + id);
        return ApiResponse.ok(saved);
    }

    @PostMapping("/workflows")
    public ApiResponse<WorkflowService.Detail> create(@RequestBody CreateRequest request) {
        WorkflowService.Detail created = service.create(CurrentActor.get(), request.name(), request.description(),
                request.template(), request.icon());
        audit("workflow.create", "WORKFLOW", created.id(), "LOW", null);
        return ApiResponse.ok(created);
    }

    @GetMapping("/workflows/{id}")
    public ApiResponse<WorkflowService.Detail> detail(@PathVariable String id) {
        return ApiResponse.ok(service.detail(CurrentActor.get(), id));
    }

    @AuditedAction(action = "workflow.update", resourceType = "WORKFLOW")
    @PatchMapping("/workflows/{id}")
    public ApiResponse<WorkflowService.Detail> update(@PathVariable String id, @RequestBody UpdateRequest request) {
        return ApiResponse.ok(service.update(CurrentActor.get(), id, request.name(), request.description(), request.status(),
                request.icon()));
    }

    @AuditedAction(action = "workflow.delete", resourceType = "WORKFLOW", riskLevel = "HIGH")
    @DeleteMapping("/workflows/{id}")
    public ApiResponse<Void> delete(@PathVariable String id) {
        service.delete(CurrentActor.get(), id);
        shareLinks.deleteAllFor(com.shimeta.service.share.WorkflowShareTargets.PREFIX + id);
        publishChannels.deleteAllFor(com.shimeta.service.share.WorkflowShareTargets.PREFIX + id);
        return ApiResponse.ok(null);
    }

    @PostMapping("/workflows/{id}/copy")
    public ApiResponse<WorkflowService.Detail> copy(@PathVariable String id) {
        WorkflowService.Detail copy = service.copy(CurrentActor.get(), id);
        audit("workflow.copy", "WORKFLOW", copy.id(), "LOW", "from:" + id);
        return ApiResponse.ok(copy);
    }

    @PutMapping("/workflows/{id}/draft")
    public ApiResponse<WorkflowService.Detail> saveDraft(@PathVariable String id, @RequestBody DraftRequest request) {
        return ApiResponse.ok(service.saveDraft(CurrentActor.get(), id, request.revision(), request.definition()));
    }

    @PostMapping("/workflows/{id}/validate")
    public ApiResponse<List<WorkflowValidator.Issue>> validate(@PathVariable String id, @RequestBody RunRequest request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.VIEW);
        List<WorkflowValidator.Issue> issues = new java.util.ArrayList<>(validator.validate(request.definition()));
        issues.addAll(resources.issues(request.definition(), service.resourceActor(CurrentActor.get(), id)));
        return ApiResponse.ok(issues);
    }

    /** 试运行页面上的图，不写会话、不计统计；带 agentId 时真实查知识库、调用模型 */
    @PostMapping("/workflows/{id}/debug-runs")
    public ApiResponse<WorkflowExecutor.Result> debugRun(@PathVariable String id, @RequestBody RunRequest request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        auditRealTools(id, request.realTools());
        return ApiResponse.ok(runtime.debug(CurrentActor.get(), id, request.definition(), request.message(),
                request.inputs(), Boolean.TRUE.equals(request.realTools()), request.session(), request.history()));
    }

    public record EnvRequest(List<WorkflowEnvService.Var> variables) {
    }

    @GetMapping("/workflows/{id}/env")
    public ApiResponse<List<WorkflowEnvService.View>> env(@PathVariable String id) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        return ApiResponse.ok(envs.view(id));
    }

    @PutMapping("/workflows/{id}/env")
    public ApiResponse<List<WorkflowEnvService.View>> saveEnv(@PathVariable String id, @RequestBody EnvRequest request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.OWNER);
        List<WorkflowEnvService.View> saved = envs.save(id, request.variables());
        audit("workflow.env.save", "WORKFLOW", id, "MEDIUM", saved.size() + " 个变量");
        return ApiResponse.ok(saved);
    }

    /** 试运行的流式版本：delta 事件是正在生成的字，done 事件是完整结果 */
    @PostMapping(value = "/workflows/{id}/debug-runs/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter debugStream(@PathVariable String id, @RequestBody RunRequest request) {
        CurrentActor actor = CurrentActor.get();
        service.require(actor, id, WorkflowAccess.Level.EDIT);
        auditRealTools(id, request.realTools());
        SseEmitter emitter = new SseEmitter(180_000L);
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        emitter.onCompletion(() -> closed.set(true));
        emitter.onTimeout(() -> closed.set(true));
        emitter.onError(e -> closed.set(true));
        java.util.function.BiConsumer<String, Object> send = (event, data) -> {
            if (closed.get()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().name(event).data(data, MediaType.APPLICATION_JSON));
            } catch (Exception e) {
                // 页面关了就停止生成
                closed.set(true);
            }
        };
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            CurrentActor.set(actor);
            // 调用链分析默认关；打开时每一步实时推 step 事件，结束前推一份完整的 trace 事件
            com.shimeta.trace.ChatTraceContext trace = null;
            if (Boolean.TRUE.equals(request.trace())) {
                trace = com.shimeta.trace.ChatTraceContext.begin(id, "工作流试运行", step -> send.accept("step", step));
                trace.traceWorkflowNodes();
            }
            try {
                WorkflowExecutor.Result result = runtime.debug(actor, id, request.definition(), request.message(),
                        request.inputs(), Boolean.TRUE.equals(request.realTools()), request.session(), request.history(),
                        new com.shimeta.service.AiChatService.StreamSink() {
                            @Override
                            public void onDelta(String text) {
                                send.accept("delta", Map.of("text", text));
                            }

                            @Override
                            public boolean cancelled() {
                                return closed.get();
                            }
                        });
                if (trace != null) {
                    send.accept("trace", trace.snapshotOk(result.model(), null, null, null,
                            result.promptTokens(), 0, result.completionTokens()));
                }
                send.accept("done", result);
            } catch (Exception e) {
                String message = e.getMessage() == null ? "运行失败" : e.getMessage();
                if (trace != null) {
                    send.accept("trace", trace.snapshotError(message));
                }
                send.accept("error", Map.of("message", message));
            } finally {
                com.shimeta.trace.ChatTraceContext.clear();
                CurrentActor.clear();
                emitter.complete();
            }
        });
        return emitter;
    }

    /** 只试一个节点，上游的值手填 */
    @PostMapping("/workflows/{id}/debug-node")
    public ApiResponse<WorkflowExecutor.NodeRun> debugNode(@PathVariable String id,
                                                           @RequestBody NodeRunRequest request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        auditRealTools(id, request.realTools());
        return ApiResponse.ok(runtime.debugNode(CurrentActor.get(), id, request.definition(), request.nodeId(),
                request.message(), request.inputs(), request.variables(), Boolean.TRUE.equals(request.realTools()),
                request.session()));
    }

    /** 真的调用工具会有实际动作，执行前就留痕 */
    private void auditRealTools(String workflowId, Boolean realTools) {
        if (Boolean.TRUE.equals(realTools)) {
            audit("workflow.debug.real_tools", "WORKFLOW", workflowId, "MEDIUM", null);
        }
    }

    @AuditedAction(action = "workflow.publish", resourceType = "WORKFLOW", riskLevel = "MEDIUM")
    @PostMapping("/workflows/{id}/versions")
    public ApiResponse<WorkflowService.VersionInfo> publish(@PathVariable String id, @RequestBody PublishRequest request) {
        return ApiResponse.ok(service.publish(CurrentActor.get(), id, request.revision(), request.note()));
    }

    @GetMapping("/workflows/{id}/versions")
    public ApiResponse<List<WorkflowService.VersionInfo>> versions(@PathVariable String id) {
        return ApiResponse.ok(service.versions(CurrentActor.get(), id));
    }

    @AuditedAction(action = "workflow.version.delete", resourceType = "WORKFLOW", riskLevel = "MEDIUM")
    @DeleteMapping("/workflows/{id}/versions/{versionId}")
    public ApiResponse<Void> deleteVersion(@PathVariable String id, @PathVariable String versionId) {
        service.deleteVersion(CurrentActor.get(), id, versionId);
        return ApiResponse.ok(null);
    }

    @AuditedAction(action = "workflow.online", resourceType = "WORKFLOW", riskLevel = "HIGH")
    @PutMapping("/workflows/{id}/online")
    public ApiResponse<WorkflowService.Detail> online(@PathVariable String id, @RequestBody ReleaseRequest request) {
        return ApiResponse.ok(service.online(CurrentActor.get(), id, request.versionId(), request.revision(),
                request.reason()));
    }

    @AuditedAction(action = "workflow.offline", resourceType = "WORKFLOW", riskLevel = "HIGH")
    @PostMapping("/workflows/{id}/offline")
    public ApiResponse<WorkflowService.Detail> offline(@PathVariable String id, @RequestBody ReleaseRequest request) {
        return ApiResponse.ok(service.offline(CurrentActor.get(), id, request.revision(), request.reason()));
    }

    @GetMapping("/workflows/{id}/releases")
    public ApiResponse<List<WorkflowService.LogInfo>> releases(@PathVariable String id) {
        return ApiResponse.ok(service.releases(CurrentActor.get(), id));
    }

    /** 运行记录：能看工作流的人才能看它的记录 */
    @GetMapping("/workflows/{id}/runs")
    public ApiResponse<PageResult<WorkflowRunService.Row>> runs(
            @PathVariable String id, @RequestParam(required = false) String status,
            @RequestParam(required = false) String channel, @RequestParam(required = false) Integer version,
            @RequestParam(required = false) String node, @RequestParam(required = false) String keyword,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String feedback,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "10") int size) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        return ApiResponse.ok(runLog.list(id,
                new WorkflowRunService.Filter(status, channel, version, node, keyword, from, to, feedback), page, size));
    }

    @GetMapping("/workflows/{id}/runs/{runId}")
    public ApiResponse<WorkflowRunService.Detail> runDetail(@PathVariable String id, @PathVariable String runId) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        audit("workflow.run.view", "WORKFLOW", id, "LOW", runId);
        return ApiResponse.ok(runLog.detail(id, runId));
    }

    @GetMapping("/workflows/{id}/run-stats")
    public ApiResponse<WorkflowRunService.Stats> runStats(@PathVariable String id,
                                                          @RequestParam(defaultValue = "7") int days,
                                                          @RequestParam(required = false) Integer version,
                                                          @RequestParam(required = false) String channel) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        return ApiResponse.ok(runLog.stats(id, days, version, channel));
    }

    /** 画布热力图 */
    @GetMapping("/workflows/{id}/node-stats")
    public ApiResponse<WorkflowRunService.NodeStats> nodeStats(@PathVariable String id,
                                                               @RequestParam(defaultValue = "7") int days,
                                                               @RequestParam(required = false) Integer version) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.VIEW);
        return ApiResponse.ok(runLog.nodeStats(id, days, version));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private WorkflowAlertService alerts;

    @GetMapping("/workflows/{id}/alerts")
    public ApiResponse<WorkflowAlertService.View> alerts(@PathVariable String id) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        return ApiResponse.ok(alerts.view(id));
    }

    @AuditedAction(action = "workflow.alert.save", resourceType = "WORKFLOW", riskLevel = "MEDIUM")
    @PutMapping("/workflows/{id}/alerts")
    public ApiResponse<WorkflowAlertService.View> saveAlerts(@PathVariable String id,
                                                             @RequestBody WorkflowAlertService.Save request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.OWNER);
        return ApiResponse.ok(alerts.save(id, request));
    }

    // ---------- 评测、上线规则 ----------

    public record EvalCases(List<com.shimeta.service.WorkflowEvalService.CaseRequest> cases) {
    }

    public record EvalRunRequest(String versionId) {
    }

    public record GateRequest(boolean enabled, int minPassRate) {
    }

    public record CanaryRequest(String versionId, int percent, List<String> channels) {
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.shimeta.service.WorkflowEvalService evals;
    @org.springframework.beans.factory.annotation.Autowired
    private WorkflowRuleService releaseRules;

    @GetMapping("/workflows/{id}/eval")
    public ApiResponse<com.shimeta.service.WorkflowEvalService.Overview> eval(@PathVariable String id) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.VIEW);
        return ApiResponse.ok(evals.overview(id));
    }

    @PostMapping("/workflows/{id}/eval/cases")
    public ApiResponse<Integer> addCases(@PathVariable String id, @RequestBody EvalCases request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        return ApiResponse.ok(evals.add(id, request.cases()));
    }

    @PutMapping("/workflows/{id}/eval/cases/{caseId}")
    public ApiResponse<Void> updateCase(@PathVariable String id, @PathVariable String caseId,
                                        @RequestBody com.shimeta.service.WorkflowEvalService.CaseRequest request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        evals.update(id, caseId, request);
        return ApiResponse.ok(null);
    }

    @DeleteMapping("/workflows/{id}/eval/cases/{caseId}")
    public ApiResponse<Void> deleteCase(@PathVariable String id, @PathVariable String caseId) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        evals.delete(id, caseId);
        return ApiResponse.ok(null);
    }

    @AuditedAction(action = "workflow.eval.run", resourceType = "WORKFLOW", riskLevel = "LOW")
    @PostMapping("/workflows/{id}/eval/runs")
    public ApiResponse<com.shimeta.service.WorkflowEvalService.RunView> startEval(@PathVariable String id,
                                                                                 @RequestBody EvalRunRequest request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        return ApiResponse.ok(evals.start(CurrentActor.get(), id, request.versionId()));
    }

    @GetMapping("/workflows/{id}/eval/runs/{runId}")
    public ApiResponse<com.shimeta.service.WorkflowEvalService.RunDetail> evalRun(@PathVariable String id,
                                                                                @PathVariable String runId) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.VIEW);
        return ApiResponse.ok(evals.detail(id, runId));
    }

    @GetMapping("/workflows/{id}/release-rules")
    public ApiResponse<WorkflowRuleService.View> releaseRules(@PathVariable String id) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.VIEW);
        return ApiResponse.ok(releaseRules.view(id));
    }

    @AuditedAction(action = "workflow.gate.save", resourceType = "WORKFLOW", riskLevel = "MEDIUM")
    @PutMapping("/workflows/{id}/release-rules/gate")
    public ApiResponse<WorkflowRuleService.View> gate(@PathVariable String id, @RequestBody GateRequest request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.OWNER);
        return ApiResponse.ok(releaseRules.gate(id, request.enabled(), request.minPassRate()));
    }

    @AuditedAction(action = "workflow.canary", resourceType = "WORKFLOW", riskLevel = "HIGH")
    @PutMapping("/workflows/{id}/release-rules/canary")
    public ApiResponse<WorkflowRuleService.View> canary(@PathVariable String id, @RequestBody CanaryRequest request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.OWNER);
        return ApiResponse.ok(releaseRules.canary(CurrentActor.get(), id, request.versionId(), request.percent(),
                request.channels()));
    }

    // ---------- 触发器、批量运行 ----------

    public record BatchItems(List<com.shimeta.service.WorkflowTaskService.Item> items) {
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.shimeta.service.WorkflowTriggerService triggers;
    @org.springframework.beans.factory.annotation.Autowired
    private com.shimeta.service.WorkflowTaskService tasks;

    @GetMapping("/workflows/{id}/triggers")
    public ApiResponse<List<com.shimeta.service.WorkflowTriggerService.View>> triggers(@PathVariable String id) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.OWNER);
        return ApiResponse.ok(triggers.list(id));
    }

    @AuditedAction(action = "workflow.trigger.create", resourceType = "WORKFLOW", riskLevel = "HIGH")
    @PostMapping("/workflows/{id}/triggers")
    public ApiResponse<com.shimeta.service.WorkflowTriggerService.View> createTrigger(
            @PathVariable String id, @RequestBody com.shimeta.service.WorkflowTriggerService.Save request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.OWNER);
        return ApiResponse.ok(triggers.create(id, request));
    }

    @AuditedAction(action = "workflow.trigger.update", resourceType = "WORKFLOW", riskLevel = "HIGH")
    @PutMapping("/workflows/{id}/triggers/{triggerId}")
    public ApiResponse<com.shimeta.service.WorkflowTriggerService.View> updateTrigger(
            @PathVariable String id, @PathVariable String triggerId,
            @RequestBody com.shimeta.service.WorkflowTriggerService.Save request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.OWNER);
        return ApiResponse.ok(triggers.update(id, triggerId, request));
    }

    @AuditedAction(action = "workflow.trigger.delete", resourceType = "WORKFLOW", riskLevel = "MEDIUM")
    @DeleteMapping("/workflows/{id}/triggers/{triggerId}")
    public ApiResponse<Void> deleteTrigger(@PathVariable String id, @PathVariable String triggerId) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.OWNER);
        triggers.delete(id, triggerId);
        return ApiResponse.ok(null);
    }

    @AuditedAction(action = "workflow.trigger.token", resourceType = "WORKFLOW", riskLevel = "HIGH")
    @PostMapping("/workflows/{id}/triggers/{triggerId}/token")
    public ApiResponse<com.shimeta.service.WorkflowTriggerService.View> resetToken(@PathVariable String id,
                                                                                 @PathVariable String triggerId) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.OWNER);
        return ApiResponse.ok(triggers.resetToken(id, triggerId));
    }

    @AuditedAction(action = "workflow.trigger.run", resourceType = "WORKFLOW", riskLevel = "MEDIUM")
    @PostMapping("/workflows/{id}/triggers/{triggerId}/run")
    public ApiResponse<com.shimeta.service.WorkflowTaskService.View> runTrigger(@PathVariable String id,
                                                                               @PathVariable String triggerId) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.OWNER);
        return ApiResponse.ok(triggers.runNow(id, triggerId));
    }

    @GetMapping("/workflows/{id}/tasks")
    public ApiResponse<PageResult<com.shimeta.service.WorkflowTaskService.View>> tasks(
            @PathVariable String id, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        return ApiResponse.ok(tasks.list(id, page, size));
    }

    @AuditedAction(action = "workflow.batch", resourceType = "WORKFLOW", riskLevel = "MEDIUM")
    @PostMapping("/workflows/{id}/batches")
    public ApiResponse<String> batch(@PathVariable String id, @RequestBody BatchItems request) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.OWNER);
        return ApiResponse.ok(tasks.batch(id, request.items(), "batch", null));
    }

    @GetMapping("/workflows/{id}/batches/{batchId}")
    public ApiResponse<List<com.shimeta.service.WorkflowTaskService.View>> batchResults(@PathVariable String id,
                                                                                       @PathVariable String batchId) {
        service.require(CurrentActor.get(), id, WorkflowAccess.Level.EDIT);
        return ApiResponse.ok(tasks.batchResults(id, batchId));
    }

    // ---------- 导入导出、对比、协作 ----------

    public record ImportRequest(WorkflowTemplates.FlowFile file, String name, Map<String, Object> values) {
    }

    public record ShareRequest(String level) {
    }

    @AuditedAction(action = "workflow.export", resourceType = "WORKFLOW", riskLevel = "MEDIUM")
    @GetMapping("/workflows/{id}/export")
    public ApiResponse<WorkflowTemplates.FlowFile> export(@PathVariable String id) {
        return ApiResponse.ok(templates.export(CurrentActor.get(), id));
    }

    @PostMapping("/workflows/import/preview")
    public ApiResponse<WorkflowTemplates.View> importPreview(@RequestBody ImportRequest request) {
        return ApiResponse.ok(templates.preview(CurrentActor.get(), request.file()));
    }

    @PostMapping("/workflows/import")
    public ApiResponse<WorkflowService.Detail> importFile(@RequestBody ImportRequest request) {
        WorkflowService.Detail created = templates.importFile(CurrentActor.get(), request.file(), request.name(),
                request.values());
        audit("workflow.create", "WORKFLOW", created.id(), "LOW", "import");
        return ApiResponse.ok(created);
    }

    @GetMapping("/workflows/{id}/diff")
    public ApiResponse<WorkflowDiff.Result> diff(@PathVariable String id, @RequestParam(required = false) String from,
                                                 @RequestParam(required = false) String to) {
        return ApiResponse.ok(service.diff(CurrentActor.get(), id, from, to));
    }

    @GetMapping("/workflows/{id}/collaborators")
    public ApiResponse<List<WorkflowAccess.Collaborator>> collaborators(@PathVariable String id) {
        return ApiResponse.ok(service.collaborators(CurrentActor.get(), id));
    }

    @AuditedAction(action = "workflow.share", resourceType = "WORKFLOW", riskLevel = "HIGH")
    @PutMapping("/workflows/{id}/collaborators/{userId}")
    public ApiResponse<List<WorkflowAccess.Collaborator>> share(@PathVariable String id, @PathVariable String userId,
                                                                @RequestBody ShareRequest request) {
        return ApiResponse.ok(service.share(CurrentActor.get(), id, userId, request.level()));
    }

    @AuditedAction(action = "workflow.unshare", resourceType = "WORKFLOW", riskLevel = "HIGH")
    @DeleteMapping("/workflows/{id}/collaborators/{userId}")
    public ApiResponse<List<WorkflowAccess.Collaborator>> unshare(@PathVariable String id, @PathVariable String userId) {
        return ApiResponse.ok(service.unshare(CurrentActor.get(), id, userId));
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
