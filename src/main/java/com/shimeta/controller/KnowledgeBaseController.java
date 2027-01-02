package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.KnowledgeIndexVersion;
import com.shimeta.model.PageResult;
import com.shimeta.rag.dto.CreateFaqRequest;
import com.shimeta.rag.dto.CreateKnowledgeBaseRequest;
import com.shimeta.rag.dto.KnowledgeCostStatsDto;
import com.shimeta.rag.dto.KnowledgeEngineInfo;
import com.shimeta.rag.dto.RagEvalCaseRequest;
import com.shimeta.rag.dto.RagEvalRunRequest;
import com.shimeta.rag.dto.RetrievalTestRequest;
import com.shimeta.rag.dto.UpdateFaqRequest;
import com.shimeta.rag.dto.UpdateKnowledgeBaseRequest;
import com.shimeta.rag.engine.RetrievalResult;
import com.shimeta.rag.cache.SemanticCacheService;
import com.shimeta.rag.graph.GraphRagService;
import com.shimeta.rag.offline.OfflineRagGovernanceService;
import com.shimeta.model.RagEvalCase;
import com.shimeta.model.RagEvalRun;
import com.shimeta.model.RagEvalSet;
import com.shimeta.service.KnowledgeBaseService;
import com.shimeta.service.RagEvaluationService;
import com.shimeta.security.CurrentActor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/knowledge-bases")
public class KnowledgeBaseController {

    private final KnowledgeBaseService knowledgeBaseService;
    private final RagEvaluationService ragEvaluationService;

    public KnowledgeBaseController(KnowledgeBaseService knowledgeBaseService,
                                   RagEvaluationService ragEvaluationService) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.ragEvaluationService = ragEvaluationService;
    }

    private com.shimeta.service.KnowledgeDocumentDetailService documentDetailService;
    private com.shimeta.service.DocumentIndexingService documentIndexingService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDocumentDetailService(com.shimeta.service.KnowledgeDocumentDetailService documentDetailService) {
        this.documentDetailService = documentDetailService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDocumentIndexingService(com.shimeta.service.DocumentIndexingService documentIndexingService) {
        this.documentIndexingService = documentIndexingService;
    }

    private boolean checkAdmin() {
        CurrentActor actor = CurrentActor.get();
        return actor != null && actor.isSuperAdmin();
    }

    // ==================== 知识库基础 CRUD ====================

    @GetMapping
    public ResponseEntity<ApiResponse<PageResult<KnowledgeBase>>> list(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String provider,
            @RequestParam(required = false) String ownerId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "12") int size) {
        PageResult<KnowledgeBase> result = knowledgeBaseService.searchKnowledgeBases(
                keyword, provider, page, size, CurrentActor.get(), ownerId);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    @GetMapping("/engine")
    public ResponseEntity<ApiResponse<KnowledgeEngineInfo>> engine() {
        return ResponseEntity.ok(ApiResponse.ok(knowledgeBaseService.getEngineInfo()));
    }

    @GetMapping("/{id:^(?!engine$).+}")
    public ResponseEntity<ApiResponse<KnowledgeBase>> getById(@PathVariable String id) {
        try {
            KnowledgeBase kb = knowledgeBaseService.getKnowledgeBaseById(id);
            return ResponseEntity.ok(ApiResponse.ok(kb));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping
    public ResponseEntity<ApiResponse<KnowledgeBase>> create(@RequestBody CreateKnowledgeBaseRequest req) {
        try {
            KnowledgeBase kb = knowledgeBaseService.createKnowledgeBase(req);
            String msg = "DIFY".equalsIgnoreCase(kb.getProvider())
                    ? "知识库创建成功并已同步至 Dify RAG 引擎"
                    : "知识库创建成功";
            return ResponseEntity.ok(ApiResponse.ok(msg, kb));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/{id}")
    public ResponseEntity<ApiResponse<KnowledgeBase>> update(
            @PathVariable String id,
            @RequestBody UpdateKnowledgeBaseRequest req) {
        try {
            KnowledgeBase kb = knowledgeBaseService.updateKnowledgeBase(id, req);
            return ResponseEntity.ok(ApiResponse.ok("知识库信息更新成功", kb));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<Void>> delete(@PathVariable String id) {
        try {
            knowledgeBaseService.deleteKnowledgeBase(id);
            return ResponseEntity.ok(ApiResponse.ok("知识库已彻底删除", null));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/sync-from-dify")
    public ResponseEntity<ApiResponse<Map<String, Object>>> syncFromDify() {
        if (!checkAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("权限不足：仅超级管理员可全量同步外部知识库"));
        }
        try {
            Map<String, Object> result = knowledgeBaseService.syncFromDify();
            return ResponseEntity.ok(ApiResponse.ok("Dify 知识库数据同步完成", result));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    // ==================== 文档库文件管理 ====================

    @PostMapping("/{id}/documents/upload")
    public ResponseEntity<ApiResponse<List<KnowledgeDocument>>> uploadDocuments(
            @PathVariable String id,
            @RequestParam("files") List<MultipartFile> files,
            @RequestParam(value = "chunkSettings", required = false) String chunkSettings,
            @RequestParam(value = "async", defaultValue = "false") boolean async,
            @RequestParam(value = "autoExtractQa", defaultValue = "false") boolean autoExtractQa) {
        try {
            List<KnowledgeDocument> uploaded = async
                    ? knowledgeBaseService.uploadDocumentsAsync(id, files, chunkSettings, autoExtractQa, CurrentActor.get())
                    : knowledgeBaseService.uploadDocuments(id, files, chunkSettings, CurrentActor.get());
            String msg = async
                    ? "已接收 " + uploaded.size() + " 个文档，正在后台解析并建立向量索引"
                    : "已成功上传 " + uploaded.size() + " 个文档至知识库";
            return ResponseEntity.ok(ApiResponse.ok(msg, uploaded));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    /** 查询知识库文档异步建索引的实时百分比进度 */
    @GetMapping("/{id}/documents/indexing-progress")
    public ResponseEntity<ApiResponse<List<com.shimeta.service.DocumentIndexingService.ProgressSnapshot>>> getIndexingProgress(
            @PathVariable String id) {
        try {
            knowledgeBaseService.getKnowledgeBaseById(id);
            List<com.shimeta.service.DocumentIndexingService.ProgressSnapshot> list = documentIndexingService != null
                    ? documentIndexingService.listProgress(id)
                    : List.of();
            return ResponseEntity.ok(ApiResponse.ok(list));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    /** 上传前预览分块：只解析和切片，不入库 */
    @PostMapping("/{id}/documents/preview")
    public ResponseEntity<ApiResponse<Map<String, Object>>> previewDocument(
            @PathVariable String id,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "chunkSettings", required = false) String chunkSettings) {
        try {
            return ResponseEntity.ok(ApiResponse.ok(knowledgeBaseService.previewDocumentChunks(id, file, chunkSettings,
                    com.shimeta.security.CurrentActor.get())));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @GetMapping("/{id}/documents")
    public ResponseEntity<ApiResponse<PageResult<KnowledgeDocument>>> listDocuments(
            @PathVariable String id,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        try {
            PageResult<KnowledgeDocument> result = knowledgeBaseService.searchDocuments(id, keyword, status, page, size);
            if (documentDetailService != null && result.getRecords() != null) {
                documentDetailService.fillChunkCounts(result.getRecords());
            }
            if (documentIndexingService != null && result.getRecords() != null) {
                documentIndexingService.fillProgress(result.getRecords());
            }
            return ResponseEntity.ok(ApiResponse.ok(result));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/{id}/documents/{docId}")
    public ResponseEntity<ApiResponse<Void>> deleteDocument(
            @PathVariable String id,
            @PathVariable String docId) {
        try {
            knowledgeBaseService.deleteDocument(id, docId);
            return ResponseEntity.ok(ApiResponse.ok("文档已成功删除", null));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/{id}/documents/{docId}/refresh")
    public ResponseEntity<ApiResponse<KnowledgeDocument>> refreshDocument(
            @PathVariable String id,
            @PathVariable String docId) {
        try {
            KnowledgeDocument doc = knowledgeBaseService.refreshDocumentStatus(id, docId);
            if (documentIndexingService != null && doc != null) {
                documentIndexingService.fillProgress(List.of(doc));
            }
            return ResponseEntity.ok(ApiResponse.ok("文档状态刷新成功", doc));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    // ==================== 问答对 (FAQ) 管理 ====================

    @GetMapping("/{id}/faqs")
    public ResponseEntity<ApiResponse<PageResult<KnowledgeFaq>>> listFaqs(
            @PathVariable String id,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String scope,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size) {
        try {
            PageResult<KnowledgeFaq> result = knowledgeBaseService.searchFaqs(id, keyword, category,
                    com.shimeta.service.FaqSearch.Scope.parse(scope), page, size, CurrentActor.get());
            return ResponseEntity.ok(ApiResponse.ok(result));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    @GetMapping("/{id}/faqs/{faqId}")
    public ResponseEntity<ApiResponse<KnowledgeFaq>> getFaq(@PathVariable String id, @PathVariable String faqId) {
        try {
            return ResponseEntity.ok(ApiResponse.ok(knowledgeBaseService.getFaq(id, faqId, CurrentActor.get())));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    @GetMapping("/{id}/faqs/categories")
    public ResponseEntity<ApiResponse<List<String>>> listFaqCategories(@PathVariable String id) {
        try {
            List<String> categories = knowledgeBaseService.getFaqCategories(id);
            return ResponseEntity.ok(ApiResponse.ok(categories));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/{id}/faqs")
    public ResponseEntity<ApiResponse<KnowledgeFaq>> createFaq(
            @PathVariable String id,
            @RequestBody CreateFaqRequest req) {
        try {
            KnowledgeFaq faq = knowledgeBaseService.createFaq(id, req);
            return ResponseEntity.ok(ApiResponse.ok("FAQ 问答创建成功并已向量化", faq));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/{id}/faqs/{faqId}")
    public ResponseEntity<ApiResponse<KnowledgeFaq>> updateFaq(
            @PathVariable String id,
            @PathVariable String faqId,
            @RequestBody UpdateFaqRequest req) {
        try {
            KnowledgeFaq faq = knowledgeBaseService.updateFaq(id, faqId, req);
            return ResponseEntity.ok(ApiResponse.ok("FAQ 问答更新成功", faq));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/{id}/faqs/{faqId}")
    public ResponseEntity<ApiResponse<Void>> deleteFaq(
            @PathVariable String id,
            @PathVariable String faqId) {
        try {
            knowledgeBaseService.deleteFaq(id, faqId);
            return ResponseEntity.ok(ApiResponse.ok("FAQ 问答已删除", null));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    // ==================== 图片与视频上传辅助 ====================

    @PostMapping("/upload-image")
    public ResponseEntity<ApiResponse<Map<String, String>>> uploadImage(@RequestParam("file") MultipartFile file) {
        try {
            String url = knowledgeBaseService.saveFaqImage(file);
            return ResponseEntity.ok(ApiResponse.ok("图片上传成功", Map.of("url", url)));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/upload-video")
    public ResponseEntity<ApiResponse<Map<String, String>>> uploadVideo(@RequestParam("file") MultipartFile file) {
        try {
            String url = knowledgeBaseService.saveFaqVideo(file);
            return ResponseEntity.ok(ApiResponse.ok("视频上传成功", Map.of("url", url)));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    // ==================== 召回测试与索引版本 (Phase P1) ====================

    /** 深度检索调试：一个问题能取到的全部证据 */
    public record EvidenceRequest(String query, String cursor, Integer maxTokens) {
    }

    @PostMapping("/{id}/evidence")
    public ResponseEntity<ApiResponse<com.shimeta.rag.deep.EvidencePage>> evidence(
            @PathVariable String id,
            @RequestBody EvidenceRequest req) {
        try {
            return ResponseEntity.ok(ApiResponse.ok("取证据完成", knowledgeBaseService.previewEvidence(
                    id, req.query(), req.cursor(), req.maxTokens(), CurrentActor.get())));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }
    @PostMapping("/{id}/retrieval-test")
    public ResponseEntity<ApiResponse<RetrievalResult>> testRetrieval(
            @PathVariable String id,
            @RequestBody RetrievalTestRequest req) {
        try {
            RetrievalResult result = knowledgeBaseService.testRetrieval(id, req);
            return ResponseEntity.ok(ApiResponse.ok("召回测试完成", result));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error("召回测试失败: " + e.getMessage()));
        }
    }

    @GetMapping("/{id}/index-versions")
    public ResponseEntity<ApiResponse<List<KnowledgeIndexVersion>>> listIndexVersions(@PathVariable String id) {
        try {
            List<KnowledgeIndexVersion> versions = knowledgeBaseService.getIndexVersions(id);
            return ResponseEntity.ok(ApiResponse.ok(versions));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error("获取索引版本失败: " + e.getMessage()));
        }
    }

    // ==================== 成本治理 ====================

    @GetMapping("/{id}/cost-stats")
    public ResponseEntity<ApiResponse<KnowledgeCostStatsDto>> getCostStats(@PathVariable String id) {
        try {
            KnowledgeCostStatsDto stats = knowledgeBaseService.getCostStats(id);
            return ResponseEntity.ok(ApiResponse.ok("获取知识库成本与治理指标成功", stats));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error("获取成本指标失败: " + e.getMessage()));
        }
    }

    // ==================== P4 语义缓存、多模态与 GraphRAG 端点 ====================

    @GetMapping("/{id}/cache/stats")
    public ResponseEntity<ApiResponse<SemanticCacheService.CacheStats>> getCacheStats(@PathVariable String id) {
        try {
            SemanticCacheService.CacheStats stats = knowledgeBaseService.getCacheStats(id);
            return ResponseEntity.ok(ApiResponse.ok("获取语义缓存统计成功", stats));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error("获取缓存统计失败: " + e.getMessage()));
        }
    }

    @PostMapping("/{id}/cache/clear")
    public ResponseEntity<ApiResponse<String>> clearCache(@PathVariable String id) {
        try {
            knowledgeBaseService.clearCache(id);
            return ResponseEntity.ok(ApiResponse.ok("语义缓存已清空", "SUCCESS"));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error("清空缓存失败: " + e.getMessage()));
        }
    }

    @PostMapping("/{id}/images/reembed")
    public ResponseEntity<ApiResponse<Map<String, Object>>> reembedImages(@PathVariable String id) {
        try {
            int count = knowledgeBaseService.reembedImages(id);
            return ResponseEntity.ok(ApiResponse.ok("图片多模态向量回填重计算完成", Map.of("reembeddedCount", count)));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error("图片重向量化失败: " + e.getMessage()));
        }
    }

    /** 图谱三元组分页（可搜索）；一次全部返回会让浏览器卡死 */
    @GetMapping("/{id}/graph/triplets")
    public ResponseEntity<ApiResponse<Map<String, Object>>> getKnowledgeGraphPage(@PathVariable String id,
                                                                              @RequestParam(required = false) String keyword,
                                                                              @RequestParam(defaultValue = "1") int page,
                                                                              @RequestParam(defaultValue = "20") int size) {
        try {
            return ResponseEntity.ok(ApiResponse.ok(knowledgeBaseService.getKnowledgeGraphPage(id, keyword, page, size, CurrentActor.get())));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @GetMapping("/{id}/graph")
    public ResponseEntity<ApiResponse<GraphRagService.KnowledgeGraphData>> getKnowledgeGraph(@PathVariable String id) {
        try {
            GraphRagService.KnowledgeGraphData data = knowledgeBaseService.getKnowledgeGraph(id);
            return ResponseEntity.ok(ApiResponse.ok("获取知识图谱拓扑数据成功", data));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error("获取知识图谱失败: " + e.getMessage()));
        }
    }

    @PostMapping("/{id}/eval-cases")
    public ResponseEntity<ApiResponse<RagEvalCase>> saveEvalCase(@PathVariable String id, @RequestBody RagEvalCaseRequest req) {
        return evalAction("评测题目已保存", () -> ragEvaluationService.saveCase(id, req, CurrentActor.get()));
    }

    @PostMapping("/{id}/eval-cases/batch")
    public ResponseEntity<ApiResponse<List<RagEvalCase>>> saveEvalCases(@PathVariable String id, @RequestBody List<RagEvalCaseRequest> req) {
        return evalAction("评测题目已导入", () -> ragEvaluationService.saveCases(id, req, CurrentActor.get()));
    }

    @PutMapping("/{id}/eval-cases/{caseId}")
    public ResponseEntity<ApiResponse<RagEvalCase>> updateEvalCase(@PathVariable String id, @PathVariable String caseId,
                                                                   @RequestBody RagEvalCaseRequest req) {
        return evalAction("评测题目已更新", () -> ragEvaluationService.updateCase(id, caseId, req, CurrentActor.get()));
    }

    @DeleteMapping("/{id}/eval-cases/{caseId}")
    public ResponseEntity<ApiResponse<Void>> deleteEvalCase(@PathVariable String id, @PathVariable String caseId) {
        return evalAction("评测题目已删除", () -> {
            ragEvaluationService.deleteCase(id, caseId, CurrentActor.get());
            return null;
        });
    }

    @GetMapping("/{id}/eval-cases")
    public ResponseEntity<ApiResponse<List<RagEvalCase>>> listEvalCases(@PathVariable String id) {
        return evalAction(null, () -> ragEvaluationService.listCases(id, CurrentActor.get()));
    }

    @PostMapping("/{id}/eval-sets/freeze")
    public ResponseEntity<ApiResponse<RagEvalSet>> freezeEvalSet(@PathVariable String id) {
        return evalAction("评测集已冻结", () -> ragEvaluationService.freeze(id, CurrentActor.get()));
    }

    @PostMapping("/{id}/eval-runs")
    public ResponseEntity<ApiResponse<RagEvaluationService.RunView>> runEval(
            @PathVariable String id, @RequestBody(required = false) RagEvalRunRequest req) {
        return evalAction("评测已开始", () -> ragEvaluationService.startRun(id, req, CurrentActor.get()));
    }

    @GetMapping("/{id}/eval-runs")
    public ResponseEntity<ApiResponse<List<RagEvaluationService.RunView>>> listEvalRuns(@PathVariable String id) {
        return evalAction(null, () -> ragEvaluationService.listRuns(id, CurrentActor.get()));
    }

    @GetMapping("/{id}/eval-runs/{runId}")
    public ResponseEntity<ApiResponse<RagEvaluationService.RunView>> getEvalRun(@PathVariable String id, @PathVariable String runId) {
        return evalAction(null, () -> ragEvaluationService.getRun(id, runId, CurrentActor.get()));
    }

    @DeleteMapping("/{id}/eval-runs/{runId}")
    public ResponseEntity<ApiResponse<Void>> deleteEvalRun(@PathVariable String id, @PathVariable String runId) {
        return evalAction("评测记录已删除", () -> {
            ragEvaluationService.deleteRun(id, runId, CurrentActor.get());
            return null;
        });
    }

    private com.shimeta.service.KnowledgeIndexRebuildService rebuildService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRebuildService(com.shimeta.service.KnowledgeIndexRebuildService rebuildService) {
        this.rebuildService = rebuildService;
    }

    /** 用保存的原件重建通用知识库的索引（解析、切片方式升级后让已有文档生效），后台逐个文档处理 */
    @PostMapping("/{id}/rebuild-index")
    public ResponseEntity<ApiResponse<com.shimeta.service.KnowledgeIndexRebuildService.Status>> rebuildIndex(@PathVariable String id) {
        return evalAction("已开始重建索引", () -> rebuildService.start(id, CurrentActor.get()));
    }

    @GetMapping("/{id}/rebuild-index")
    public ResponseEntity<ApiResponse<com.shimeta.service.KnowledgeIndexRebuildService.Status>> rebuildIndexStatus(@PathVariable String id) {
        return evalAction(null, () -> rebuildService.status(id, CurrentActor.get()));
    }

    private <T> ResponseEntity<ApiResponse<T>> evalAction(String message, java.util.function.Supplier<T> action) {
        try {
            T data = action.get();
            return ResponseEntity.ok(message != null ? ApiResponse.ok(message, data) : ApiResponse.ok(data));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @GetMapping("/{id}/offline-status")
    public ResponseEntity<ApiResponse<OfflineRagGovernanceService.OfflineReadinessReport>> getOfflineStatus(@PathVariable String id) {
        try {
            OfflineRagGovernanceService.OfflineReadinessReport report = knowledgeBaseService.getOfflineReadinessReport(id);
            return ResponseEntity.ok(ApiResponse.ok("获取私有化离线闭环状态成功", report));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error("获取离线状态失败: " + e.getMessage()));
        }
    }

    @GetMapping("/offline-status")
    public ResponseEntity<ApiResponse<OfflineRagGovernanceService.OfflineReadinessReport>> getGlobalOfflineStatus() {
        try {
            OfflineRagGovernanceService.OfflineReadinessReport report = knowledgeBaseService.getOfflineReadinessReport(null);
            return ResponseEntity.ok(ApiResponse.ok("获取平台全局私有化离线闭环状态成功", report));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ApiResponse.error("获取全局离线状态失败: " + e.getMessage()));
        }
    }
}
