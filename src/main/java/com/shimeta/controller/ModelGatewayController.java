package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.EnabledToggleRequest;
import com.shimeta.model.GatewayModelOption;
import com.shimeta.model.GatewayOverview;
import com.shimeta.model.GatewayPolicy;
import com.shimeta.model.GatewayProbeRequest;
import com.shimeta.model.GatewayProbeResult;
import com.shimeta.model.LlmProviderRequest;
import com.shimeta.model.LlmProviderView;
import com.shimeta.model.DifyConfigRequest;
import com.shimeta.model.DifyConfigView;
import com.shimeta.model.EmbeddingConfigRequest;
import com.shimeta.model.EmbeddingConfigView;
import com.shimeta.model.OcrConfigRequest;
import com.shimeta.model.OcrConfigView;
import com.shimeta.model.RerankConfigRequest;
import com.shimeta.model.RerankConfigView;
import com.shimeta.service.DifyConfigService;
import com.shimeta.service.EmbeddingConfigService;
import com.shimeta.service.OcrConfigService;
import com.shimeta.service.RerankConfigService;
import com.shimeta.service.LlmGatewayService;
import com.shimeta.service.LlmVendorCatalog;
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
import org.springframework.web.bind.annotation.RestController;
import com.shimeta.security.CurrentActor;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URI;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/model-gateway")
public class ModelGatewayController {

    private final LlmGatewayService gatewayService;
    private final EmbeddingConfigService embeddingConfigService;
    private final DifyConfigService difyConfigService;
    private final OcrConfigService ocrConfigService;
    private final RerankConfigService rerankConfigService;

    public ModelGatewayController(LlmGatewayService gatewayService,
                                  EmbeddingConfigService embeddingConfigService,
                                  DifyConfigService difyConfigService,
                                  OcrConfigService ocrConfigService,
                                  RerankConfigService rerankConfigService) {
        this.gatewayService = gatewayService;
        this.embeddingConfigService = embeddingConfigService;
        this.difyConfigService = difyConfigService;
        this.ocrConfigService = ocrConfigService;
        this.rerankConfigService = rerankConfigService;
    }

    private boolean checkAdmin() {
        CurrentActor actor = CurrentActor.get();
        return actor != null && actor.isSuperAdmin();
    }

    @GetMapping({ "", "/overview" })
    public ResponseEntity<ApiResponse<GatewayOverview>> overview() {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可查看网关概览"));
        }
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.overview()));
    }

    @GetMapping("/active-route")
    public ResponseEntity<ApiResponse<Map<String, String>>> activeRoute() {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.activeRoute()));
    }

    /** 调试页选择模型通道：已启用通道及能否选用、平台默认路由。所有登录用户可查看，不含地址和 Key */
    @GetMapping("/chat-route-options")
    public ResponseEntity<ApiResponse<com.shimeta.model.ChatRouteOptions>> chatRouteOptions() {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.chatRouteOptions()));
    }

    /** 调试页测试某个可选通道现在能不能用：真实调用一次模型，不改动通道的测试状态 */
    @PostMapping("/chat-route-options/{id}/test")
    public ResponseEntity<ApiResponse<com.shimeta.model.ChatRouteOptions.TestResult>> testChatRoute(
            @PathVariable String id, @RequestBody(required = false) Map<String, String> body) {
        CurrentActor actor = CurrentActor.get();
        if (actor == null || actor.isViewer()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：只读观察员不能测试模型通道"));
        }
        String model = body != null ? body.get("model") : null;
        try {
            var result = gatewayService.testChannel(id, model, actor.getUserId());
            return ResponseEntity.ok(ApiResponse.ok(result.success() ? "通道可以使用" : "通道当前不可用", result));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            HttpStatus status = e.getMessage() != null && e.getMessage().contains("未找到")
                    ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
            return ResponseEntity.status(status).body(ApiResponse.error(e.getMessage()));
        }
    }

    @GetMapping("/catalog")
    public ResponseEntity<ApiResponse<List<LlmVendorCatalog.VendorPreset>>> catalog() {
        return ResponseEntity.ok(ApiResponse.ok(LlmVendorCatalog.all()));
    }

    @GetMapping("/models")
    public ResponseEntity<ApiResponse<List<GatewayModelOption>>> models() {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.listModels()));
    }

    @PostMapping("/providers")
    public ResponseEntity<ApiResponse<LlmProviderView>> create(@RequestBody LlmProviderRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可创建模型通道"));
        }
        try {
            LlmProviderView created = gatewayService.create(request);
            URI location = ServletUriComponentsBuilder.fromCurrentRequest()
                    .path("/{id}")
                    .buildAndExpand(created.getId())
                    .toUri();
            return ResponseEntity.created(location).body(ApiResponse.ok("模型通道已创建", created));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/providers/{id}")
    public ResponseEntity<ApiResponse<LlmProviderView>> update(@PathVariable String id,
                                                               @RequestBody LlmProviderRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可修改模型通道"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("模型通道已更新", gatewayService.update(id, request)));
        } catch (IllegalArgumentException e) {
            HttpStatus status = e.getMessage() != null && e.getMessage().contains("未找到")
                    ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
            return ResponseEntity.status(status).body(ApiResponse.error(e.getMessage()));
        }
    }

    @PatchMapping("/providers/{id}/enabled")
    public ResponseEntity<ApiResponse<LlmProviderView>> toggle(@PathVariable String id,
                                                               @RequestBody EnabledToggleRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可启停模型通道"));
        }
        if (request.getEnabled() == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error("enabled 不能为空"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("通道状态已更新", gatewayService.toggleEnabled(id, request.getEnabled())));
        } catch (IllegalArgumentException e) {
            HttpStatus status = e.getMessage() != null && e.getMessage().contains("未找到")
                    ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
            return ResponseEntity.status(status).body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/providers/{id}")
    public ResponseEntity<ApiResponse<Void>> delete(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可删除模型通道"));
        }
        try {
            gatewayService.delete(id);
            return ResponseEntity.ok(ApiResponse.ok("自定义通道已删除", null));
        } catch (IllegalArgumentException e) {
            HttpStatus status = e.getMessage() != null && e.getMessage().contains("未找到")
                    ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
            return ResponseEntity.status(status).body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/providers/{id}/probe")
    public ResponseEntity<ApiResponse<LlmProviderView>> probe(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可测试通道连通性"));
        }
        try {
            LlmProviderView view = gatewayService.probe(id);
            String message = "SUCCESS".equals(view.getLastProbeStatus()) ? "连通性探测成功" : "连通性探测失败";
            return ResponseEntity.ok(ApiResponse.ok(message, view));
        } catch (IllegalArgumentException e) {
            HttpStatus status = e.getMessage() != null && e.getMessage().contains("未找到")
                    ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
            return ResponseEntity.status(status).body(ApiResponse.error(e.getMessage()));
        }
    }

    /** v4.0：模型能力检测（会调用模型约 12 次，按通道计费） */
    @PostMapping("/providers/{id}/capability")
    public ResponseEntity<ApiResponse<LlmProviderView>> capability(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可做能力检测"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("能力检测完成", gatewayService.probeCapabilities(id)));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/probe")
    public ResponseEntity<ApiResponse<GatewayProbeResult>> testConnection(@RequestBody GatewayProbeRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可测试通道连通性"));
        }
        try {
            GatewayProbeResult result = gatewayService.testConnection(request);
            String message = result.isSuccess() ? "连通性测试通过" : "连通性测试失败";
            return ResponseEntity.ok(ApiResponse.ok(message, result));
        } catch (IllegalArgumentException e) {
            HttpStatus status = e.getMessage() != null && e.getMessage().contains("未找到")
                    ? HttpStatus.NOT_FOUND : HttpStatus.BAD_REQUEST;
            return ResponseEntity.status(status).body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/policy")
    public ResponseEntity<ApiResponse<GatewayPolicy>> savePolicy(@RequestBody GatewayPolicy policy) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可修改网关路由策略"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("路由策略已保存", gatewayService.savePolicy(policy)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    /** 按用途设置默认模型（v2.1.0 U）：每行的设置、状态和实际会用的模型；后台任务弹窗也用它显示「跟随平台默认」用的是谁 */
    @GetMapping("/usage-defaults")
    public ResponseEntity<ApiResponse<List<LlmGatewayService.UsageDefaultView>>> usageDefaults() {
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.usageDefaults()));
    }

    @PutMapping("/usage-defaults/{usage}")
    public ResponseEntity<ApiResponse<LlmGatewayService.UsageDefaultView>> saveUsageDefault(
            @PathVariable String usage, @RequestBody(required = false) LlmGatewayService.UsageDefaultRequest body) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可修改按用途设置的默认模型"));
        }
        try {
            com.shimeta.security.CurrentActor actor = com.shimeta.security.CurrentActor.get();
            return ResponseEntity.ok(ApiResponse.ok("已保存",
                    gatewayService.saveUsageDefault(usage, body, actor == null ? null : actor.getUserId())));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    // ==========================================
    // 图片理解模型（模型网关 › 图片理解）
    // ==========================================

    public record VisionModelRequest(String providerId, String model) {
    }

    @GetMapping("/vision-models")
    public ResponseEntity<ApiResponse<List<LlmGatewayService.VisionModelView>>> visionModels() {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("权限不足：仅超级管理员可查看图片理解模型"));
        }
        return ResponseEntity.ok(ApiResponse.ok(gatewayService.visionModelViews()));
    }

    @PostMapping("/vision-models")
    public ResponseEntity<ApiResponse<LlmGatewayService.VisionModelView>> addVisionModel(@RequestBody VisionModelRequest body) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("权限不足：仅超级管理员可修改图片理解模型"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("已添加", gatewayService.addVisionModel(
                    body == null ? null : body.providerId(), body == null ? null : body.model())));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/vision-models/remove")
    public ResponseEntity<ApiResponse<Void>> removeVisionModel(@RequestBody VisionModelRequest body) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("权限不足：仅超级管理员可修改图片理解模型"));
        }
        try {
            gatewayService.removeVisionModel(body == null ? null : body.providerId(), body == null ? null : body.model());
            return ResponseEntity.ok(ApiResponse.ok("已移除", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/vision-models/test")
    public ResponseEntity<ApiResponse<LlmGatewayService.VisionModelView>> testVisionModel(@RequestBody VisionModelRequest body) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("权限不足：仅超级管理员可测试图片理解模型"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok(gatewayService.testVisionModel(
                    body == null ? null : body.providerId(), body == null ? null : body.model())));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    // ==========================================
    // Embedding 向量模型管理接口
    // ==========================================
    @GetMapping("/embeddings")
    public ResponseEntity<ApiResponse<List<EmbeddingConfigView>>> listEmbeddings() {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可查看向量模型配置"));
        }
        return ResponseEntity.ok(ApiResponse.ok(embeddingConfigService.listViews()));
    }

    /**
     * 当前生效的向量模型摘要（任意登录用户可读，用于新建知识库时展示）。
     * 只返回名称 / 模型 / 维度，不含接口地址与密钥。
     */
    @GetMapping("/embeddings/active")
    public ResponseEntity<ApiResponse<Map<String, Object>>> activeEmbedding() {
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        embeddingConfigService.getActiveConfig().ifPresentOrElse(cfg -> {
            view.put("configured", true);
            view.put("name", cfg.getName());
            view.put("provider", cfg.getProvider());
            view.put("modelName", cfg.getModelName());
            view.put("dimension", cfg.getDimension());
        }, () -> {
            view.put("configured", false);
            view.put("dimension", 1024);
        });
        return ResponseEntity.ok(ApiResponse.ok(view));
    }

    @PostMapping("/embeddings")
    public ResponseEntity<ApiResponse<EmbeddingConfigView>> createEmbedding(@RequestBody EmbeddingConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可配置向量模型"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("向量模型配置已创建", embeddingConfigService.create(request)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/embeddings/{id}")
    public ResponseEntity<ApiResponse<EmbeddingConfigView>> updateEmbedding(@PathVariable String id,
                                                                           @RequestBody EmbeddingConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可更新向量模型"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("向量模型配置已更新", embeddingConfigService.update(id, request)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/embeddings/{id}/activate")
    public ResponseEntity<ApiResponse<Void>> activateEmbedding(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可切换激活向量模型"));
        }
        try {
            embeddingConfigService.activate(id);
            return ResponseEntity.ok(ApiResponse.ok("向量模型已设为当前激活生效", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    /** M4：设为图片向量模型（和文字生效的向量模型分开，只能选能处理图片的） */
    @PostMapping("/embeddings/{id}/activate-image")
    public ResponseEntity<ApiResponse<Void>> activateImageEmbedding(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可设置图片向量模型"));
        }
        try {
            embeddingConfigService.activateImage(id);
            return ResponseEntity.ok(ApiResponse.ok("已设为图片向量模型", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/embeddings/{id}/clear-image")
    public ResponseEntity<ApiResponse<Void>> clearImageEmbedding(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可设置图片向量模型"));
        }
        embeddingConfigService.clearImage(id);
        return ResponseEntity.ok(ApiResponse.ok("已不再用作图片向量模型", null));
    }

    @DeleteMapping("/embeddings/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteEmbedding(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可删除向量模型"));
        }
        try {
            embeddingConfigService.delete(id);
            return ResponseEntity.ok(ApiResponse.ok("向量模型配置已删除", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/embeddings/test-connection")
    public ResponseEntity<ApiResponse<Map<String, Object>>> testEmbeddingConnection(@RequestBody EmbeddingConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可测试向量模型连通性"));
        }
        try {
            Map<String, Object> result = embeddingConfigService.probeDraft(request);
            boolean success = Boolean.TRUE.equals(result.get("success"));
            String msg = (String) result.get("message");
            return ResponseEntity.ok(success ? ApiResponse.ok(msg, result) : ApiResponse.error(msg, result));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/embeddings/{id}/probe")
    public ResponseEntity<ApiResponse<Map<String, Object>>> probeEmbedding(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可测试向量模型连通性"));
        }
        try {
            Map<String, Object> result = embeddingConfigService.probe(id);
            boolean success = Boolean.TRUE.equals(result.get("success"));
            String msg = (String) result.get("message");
            return ResponseEntity.ok(success ? ApiResponse.ok(msg, result) : ApiResponse.error(msg, result));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    // ==========================================
    // Rerank 重排模型管理接口
    // ==========================================
    @GetMapping("/reranks")
    public ResponseEntity<ApiResponse<List<RerankConfigView>>> listReranks() {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可查看 Rerank 配置"));
        }
        return ResponseEntity.ok(ApiResponse.ok(rerankConfigService.listViews()));
    }

    /**
     * 当前生效的 Rerank 模型摘要（任意登录用户可读，用于知识库页面判断能否选择 Rerank 模式）。
     * 只返回名称和模型，不含接口地址与密钥。
     */
    @GetMapping("/reranks/active")
    public ResponseEntity<ApiResponse<Map<String, Object>>> activeRerank() {
        Map<String, Object> view = new java.util.LinkedHashMap<>();
        rerankConfigService.getActiveConfig().ifPresentOrElse(cfg -> {
            view.put("configured", true);
            view.put("name", cfg.getName());
            view.put("modelName", cfg.getModelName());
        }, () -> view.put("configured", false));
        return ResponseEntity.ok(ApiResponse.ok(view));
    }

    @PostMapping("/reranks")
    public ResponseEntity<ApiResponse<RerankConfigView>> createRerank(@RequestBody RerankConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可配置 Rerank 模型"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("Rerank 配置已创建", rerankConfigService.create(request)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/reranks/{id}")
    public ResponseEntity<ApiResponse<RerankConfigView>> updateRerank(@PathVariable String id,
                                                                      @RequestBody RerankConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可更新 Rerank 模型"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("Rerank 配置已更新", rerankConfigService.update(id, request)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/reranks/{id}/fallback")
    public ResponseEntity<ApiResponse<Void>> reranksSetFallback(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("权限不足：仅超级管理员可设置备用Rerank 模型"));
        }
        try {
            rerankConfigService.setFallback(id);
            return ResponseEntity.ok(ApiResponse.ok("已设为备用", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/reranks/fallback")
    public ResponseEntity<ApiResponse<Void>> reranksClearFallback() {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("权限不足：仅超级管理员可设置备用Rerank 模型"));
        }
        rerankConfigService.clearFallback();
        return ResponseEntity.ok(ApiResponse.ok("已取消备用", null));
    }

    @PostMapping("/reranks/{id}/activate")
    public ResponseEntity<ApiResponse<Void>> activateRerank(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可切换 Rerank 模型"));
        }
        try {
            rerankConfigService.activate(id);
            return ResponseEntity.ok(ApiResponse.ok("Rerank 模型已设为当前生效", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/reranks/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteRerank(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可删除 Rerank 模型"));
        }
        try {
            rerankConfigService.delete(id);
            return ResponseEntity.ok(ApiResponse.ok("Rerank 配置已删除", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/reranks/test-connection")
    public ResponseEntity<ApiResponse<Map<String, Object>>> testRerankConnection(@RequestBody RerankConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可测试 Rerank 连通性"));
        }
        try {
            Map<String, Object> result = rerankConfigService.probeDraft(request);
            boolean success = Boolean.TRUE.equals(result.get("success"));
            String msg = (String) result.get("message");
            return ResponseEntity.ok(success ? ApiResponse.ok(msg, result) : ApiResponse.error(msg, result));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/reranks/{id}/probe")
    public ResponseEntity<ApiResponse<Map<String, Object>>> probeRerank(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可测试 Rerank 连通性"));
        }
        try {
            Map<String, Object> result = rerankConfigService.probe(id);
            boolean success = Boolean.TRUE.equals(result.get("success"));
            String msg = (String) result.get("message");
            return ResponseEntity.ok(success ? ApiResponse.ok(msg, result) : ApiResponse.error(msg, result));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    // ==========================================
    // Dify 知识库引擎接入管理接口
    // ==========================================
    @GetMapping("/dify")
    public ResponseEntity<ApiResponse<List<DifyConfigView>>> listDify() {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可查看 Dify 接入配置"));
        }
        return ResponseEntity.ok(ApiResponse.ok(difyConfigService.listViews()));
    }

    @PostMapping("/dify")
    public ResponseEntity<ApiResponse<DifyConfigView>> createDify(@RequestBody DifyConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可添加 Dify 实例"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("Dify 实例已接入", difyConfigService.create(request)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/dify/{id}")
    public ResponseEntity<ApiResponse<DifyConfigView>> updateDify(@PathVariable String id,
                                                                 @RequestBody DifyConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可修改 Dify 配置"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("Dify 配置已更新", difyConfigService.update(id, request)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/dify/{id}/activate")
    public ResponseEntity<ApiResponse<Void>> activateDify(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可切换激活 Dify 实例"));
        }
        try {
            difyConfigService.activate(id);
            return ResponseEntity.ok(ApiResponse.ok("Dify 实例已设为当前激活生效", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/dify/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteDify(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可删除 Dify 配置"));
        }
        try {
            difyConfigService.delete(id);
            return ResponseEntity.ok(ApiResponse.ok("Dify 配置已删除", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @GetMapping("/ocr")
    public ResponseEntity<ApiResponse<List<OcrConfigView>>> listOcr() {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可查看 OCR 配置"));
        }
        return ResponseEntity.ok(ApiResponse.ok(ocrConfigService.listViews()));
    }

    @PostMapping("/ocr")
    public ResponseEntity<ApiResponse<OcrConfigView>> createOcr(@RequestBody OcrConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可配置 OCR"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("OCR 配置已创建", ocrConfigService.create(request)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/ocr/{id}")
    public ResponseEntity<ApiResponse<OcrConfigView>> updateOcr(@PathVariable String id,
                                                               @RequestBody OcrConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可更新 OCR"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok("OCR 配置已更新", ocrConfigService.update(id, request)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/ocr/{id}/fallback")
    public ResponseEntity<ApiResponse<Void>> ocrSetFallback(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("权限不足：仅超级管理员可设置备用OCR 引擎"));
        }
        try {
            ocrConfigService.setFallback(id);
            return ResponseEntity.ok(ApiResponse.ok("已设为备用", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/ocr/fallback")
    public ResponseEntity<ApiResponse<Void>> ocrClearFallback() {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("权限不足：仅超级管理员可设置备用OCR 引擎"));
        }
        ocrConfigService.clearFallback();
        return ResponseEntity.ok(ApiResponse.ok("已取消备用", null));
    }

    @PostMapping("/ocr/{id}/activate")
    public ResponseEntity<ApiResponse<Void>> activateOcr(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可切换激活 OCR"));
        }
        try {
            ocrConfigService.activate(id);
            return ResponseEntity.ok(ApiResponse.ok("OCR 已设为当前激活生效", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/ocr/{id}")
    public ResponseEntity<ApiResponse<Void>> deleteOcr(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可删除 OCR 配置"));
        }
        try {
            ocrConfigService.delete(id);
            return ResponseEntity.ok(ApiResponse.ok("OCR 配置已删除", null));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/ocr/test-connection")
    public ResponseEntity<ApiResponse<Map<String, Object>>> testOcrConnection(@RequestBody OcrConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可测试 OCR 连通性"));
        }
        try {
            Map<String, Object> result = ocrConfigService.probeDraft(request);
            boolean success = Boolean.TRUE.equals(result.get("success"));
            String msg = (String) result.get("message");
            return ResponseEntity.ok(success ? ApiResponse.ok(msg, result) : ApiResponse.error(msg, result));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/ocr/{id}/probe")
    public ResponseEntity<ApiResponse<Map<String, Object>>> probeOcr(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可测试 OCR 连通性"));
        }
        try {
            Map<String, Object> result = ocrConfigService.probe(id);
            boolean success = Boolean.TRUE.equals(result.get("success"));
            String msg = (String) result.get("message");
            return ResponseEntity.ok(success ? ApiResponse.ok(msg, result) : ApiResponse.error(msg, result));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/dify/test-connection")
    public ResponseEntity<ApiResponse<Map<String, Object>>> testDifyConnection(@RequestBody DifyConfigRequest request) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可测试 Dify 连通性"));
        }
        try {
            Map<String, Object> result = difyConfigService.probeDraft(request);
            boolean success = Boolean.TRUE.equals(result.get("success"));
            String msg = (String) result.get("message");
            return ResponseEntity.ok(success ? ApiResponse.ok(msg, result) : ApiResponse.error(msg, result));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/dify/{id}/probe")
    public ResponseEntity<ApiResponse<Map<String, Object>>> probeDify(@PathVariable String id) {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可测试 Dify 连通性"));
        }
        try {
            Map<String, Object> result = difyConfigService.probe(id);
            boolean success = Boolean.TRUE.equals(result.get("success"));
            String msg = (String) result.get("message");
            return ResponseEntity.ok(success ? ApiResponse.ok(msg, result) : ApiResponse.error(msg, result));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }
}
