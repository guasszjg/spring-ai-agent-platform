package com.shimeta.service.figure;

import com.shimeta.model.ChatAttachment;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeChunkFigure;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.rag.RetrievedChunk;
import com.shimeta.rag.SpringAiKnowledgeBaseProvider;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeChunkFigureRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeFigureRecognitionRepository;
import com.shimeta.repository.KnowledgeFigureRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.ResourceAuthorizationService;
import com.shimeta.storage.ObjectStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 图文知识库（M1 配图 + M2 检索图片文字）对外的入口：知识库设置、文档图片列表与管理、补识别、
 * 检索后选图（附件）、图片读取的签名校验。
 */
@Service
public class KnowledgeFigureService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeFigureService.class);

    /** 每次回答最多带几张参考图片 */
    public static final int MAX_ANSWER_FIGURES = 3;

    /** 文档上传完成（事务提交后）提取图片 */
    public record DocumentUploadedEvent(String knowledgeBaseId, String documentId) {
    }

    private final KnowledgeBaseRepository kbRepository;
    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeFigureRepository figureRepository;
    private final KnowledgeChunkFigureRepository linkRepository;
    private final KnowledgeFigureRecognitionRepository cacheRepository;
    private final KnowledgeDocumentChunkRepository chunkRepository;
    private final ObjectStorageService storage;
    private final ResourceAuthorizationService authorization;
    private final FigurePipeline pipeline;
    private final FigureRecognitionQueue queue;
    private final FigureRecognizers recognizers;
    private final FigureDerivedChunks derived;
    private final FigureUrlSigner signer;
    private com.shimeta.repository.OpenApiKeyRepository keyRepository;
    private com.shimeta.repository.AgentShareLinkRepository shareLinkRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAccessRepositories(com.shimeta.repository.OpenApiKeyRepository keyRepository,
                                      com.shimeta.repository.AgentShareLinkRepository shareLinkRepository) {
        this.keyRepository = keyRepository;
        this.shareLinkRepository = shareLinkRepository;
    }

    public KnowledgeFigureService(KnowledgeBaseRepository kbRepository, KnowledgeDocumentRepository documentRepository,
                                  KnowledgeFigureRepository figureRepository, KnowledgeChunkFigureRepository linkRepository,
                                  KnowledgeFigureRecognitionRepository cacheRepository,
                                  KnowledgeDocumentChunkRepository chunkRepository, ObjectStorageService storage,
                                  ResourceAuthorizationService authorization, FigurePipeline pipeline,
                                  FigureRecognitionQueue queue, FigureRecognizers recognizers,
                                  FigureDerivedChunks derived, FigureUrlSigner signer) {
        this.kbRepository = kbRepository;
        this.documentRepository = documentRepository;
        this.figureRepository = figureRepository;
        this.linkRepository = linkRepository;
        this.cacheRepository = cacheRepository;
        this.chunkRepository = chunkRepository;
        this.storage = storage;
        this.authorization = authorization;
        this.pipeline = pipeline;
        this.queue = queue;
        this.recognizers = recognizers;
        this.derived = derived;
        this.signer = signer;
    }

    // ==================== 事件：上传、重建、删除 ====================

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onUploaded(DocumentUploadedEvent e) {
        pipeline.submit(e.knowledgeBaseId(), e.documentId());
    }

    /** 重建文档后切片 ID 变了：重新取图、关联（识别结果沿用，不重复调用） */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRebuilt(SpringAiKnowledgeBaseProvider.DocumentChunksRebuiltEvent e) {
        documentRepository.findByExternalDocId(e.documentId())
                .ifPresent(doc -> pipeline.submit(doc.getKnowledgeBaseId(), doc.getId()));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRemoved(SpringAiKnowledgeBaseProvider.DocumentRemovedEvent e) {
        pipeline.deleteByChunkDocument(e.knowledgeBaseId(), e.documentId());
    }

    // ==================== 知识库设置 ====================

    public record FigureSettings(String contentMode, String imageRecognition, String providerId, String model,
                                 Integer imageLimit, Boolean cloudAllowed, Boolean textRetrieval,
                                 Boolean descriptionRetrieval, Boolean vlmReview, Boolean vectorSearch,
                                 Double vectorThreshold) {
        public FigureSettings(String contentMode, String imageRecognition, String providerId, String model,
                              Integer imageLimit, Boolean cloudAllowed, Boolean textRetrieval, Boolean descriptionRetrieval) {
            this(contentMode, imageRecognition, providerId, model, imageLimit, cloudAllowed, textRetrieval, descriptionRetrieval,
                    null, null, null);
        }

        public FigureSettings(String contentMode, String imageRecognition, String providerId, String model,
                              Integer imageLimit, Boolean cloudAllowed, Boolean textRetrieval, Boolean descriptionRetrieval,
                              Boolean vlmReview) {
            this(contentMode, imageRecognition, providerId, model, imageLimit, cloudAllowed, textRetrieval, descriptionRetrieval,
                    vlmReview, null, null);
        }
    }

    private FigureVisionReview visionReview;
    private FigureVectorService vectors;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setVectors(@org.springframework.context.annotation.Lazy FigureVectorService vectors) {
        this.vectors = vectors;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setVisionReview(FigureVisionReview visionReview) {
        this.visionReview = visionReview;
    }

    private KnowledgeBase requireKb(String kbId) {
        return kbRepository.findById(kbId).orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
    }

    private KnowledgeBase requireView(String kbId, CurrentActor actor) {
        KnowledgeBase kb = requireKb(kbId);
        if (actor == null || !authorization.canViewKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权查看该知识库");
        }
        return kb;
    }

    private KnowledgeBase requireManage(String kbId, CurrentActor actor) {
        KnowledgeBase kb = requireKb(kbId);
        if (actor == null || !authorization.canManageKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权管理该知识库");
        }
        return kb;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> settings(String kbId, CurrentActor actor) {
        return settingsView(requireView(kbId, actor), actor);
    }

    private Map<String, Object> settingsView(KnowledgeBase kb, CurrentActor actor) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contentMode", kb.textImageMode() ? KnowledgeBase.MODE_TEXT_IMAGE : KnowledgeBase.MODE_TEXT);
        out.put("imageRecognition", kb.getImageRecognition() == null ? "AUTO" : kb.getImageRecognition());
        out.put("providerId", kb.getImageRecognitionProviderId());
        out.put("model", kb.getImageRecognitionModel());
        out.put("imageLimit", kb.getImageLimit());
        out.put("cloudAllowed", Boolean.TRUE.equals(kb.getCloudImageRecognitionAllowed()));
        out.put("textRetrieval", Boolean.TRUE.equals(kb.getImageTextRetrievalEnabled()));
        out.put("descriptionRetrieval", !Boolean.FALSE.equals(kb.getImageDescriptionRetrievalEnabled()));
        // 视觉复核：开关、能不能用（用图片识别模型，遵守云端授权）
        out.put("vlmReview", Boolean.TRUE.equals(kb.getFigureVlmReview()));
        List<String> reviewReasons = new ArrayList<>();
        FigureRecognizers.Recognizer reviewer = recognizers.reviewer(kb, reviewReasons);
        out.put("reviewer", reviewer == null ? null : Map.of("model", reviewer.model(), "cloud", reviewer.cloud()));
        out.put("reviewerReason", reviewer == null ? String.join("；", reviewReasons) : null);
        out.put("canEditCloud", actor != null && actor.isSuperAdmin());
        out.put("supported", "SPRING_AI".equalsIgnoreCase(kb.getProvider()));
        FigureRecognizers.Plan plan = recognizers.plan(kb);
        out.put("recognizerAvailable", plan.available());
        out.put("recognizers", plan.recognizers().stream()
                .map(r -> Map.of("kind", r.kind(), "model", r.model(), "cloud", r.cloud())).toList());
        out.put("recognizerReason", plan.reason());
        out.put("recognitionCalls", kb.getImageRecognitionCalls() == null ? 0 : kb.getImageRecognitionCalls());
        out.put("recognitionTokens", kb.getImageRecognitionTokens() == null ? 0 : kb.getImageRecognitionTokens());
        List<KnowledgeFigure> figures = figureRepository.findByKnowledgeBaseId(kb.getId());
        out.put("figureCount", figures.size());
        out.put("linkedCount", figures.stream().filter(f -> KnowledgeFigure.LINK_LINKED.equals(f.getLinkStatus())).count());
        out.put("pendingCount", figures.stream().filter(f -> KnowledgeFigure.REC_PENDING.equals(f.getRecognitionStatus())).count());
        out.put("derivedChunks", chunkRepository.countByKnowledgeBaseIdAndFigureIdIsNotNull(kb.getId()));
        out.put("documentsToExtract", kb.textImageMode() ? countDocumentsToExtract(kb) : 0);
        // 可选的图片识别模型（模型网关里标了「支持图片输入」的）和平台默认
        List<Map<String, Object>> models = new ArrayList<>();
        Map<String, Object> platformDefault = null;
        try {
            for (var v : recognizers.gateway().visionModelViews()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("providerId", v.providerId());
                m.put("providerName", v.providerName());
                m.put("model", v.model());
                m.put("local", v.local());
                m.put("ready", v.providerReady());
                m.put("probeStatus", v.probeStatus());
                models.add(m);
            }
            var route = recognizers.gateway().resolveVisionRoute();
            if (route.isPresent()) {
                platformDefault = Map.of("providerName", route.get().provider().getName(), "model", route.get().model(),
                        "local", com.shimeta.service.LlmGatewayService.isLocalEndpoint(route.get().provider().getBaseUrl()));
            }
        } catch (RuntimeException e) {
            log.debug("读取图片识别模型失败: {}", e.getMessage());
        }
        out.put("visionModels", models);
        out.put("platformDefault", platformDefault);
        // M4 以图检索：开关、模型、门槛、已算向量的张数
        out.put("vectorSearch", Boolean.TRUE.equals(kb.getFigureVectorSearch()));
        if (vectors != null) {
            try {
                out.putAll(vectors.status(kb));
            } catch (RuntimeException e) {
                log.debug("读取图片向量状态失败: {}", e.getMessage());
            }
        }
        return out;
    }

    @Transactional
    public Map<String, Object> saveSettings(String kbId, FigureSettings req, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        if (!"SPRING_AI".equalsIgnoreCase(kb.getProvider())) {
            throw new IllegalArgumentException("Dify 知识库只有纯文字模式");
        }
        boolean wasImage = kb.textImageMode();
        boolean oldText = Boolean.TRUE.equals(kb.getImageTextRetrievalEnabled());
        boolean oldDesc = !Boolean.FALSE.equals(kb.getImageDescriptionRetrievalEnabled());
        String mode = req.contentMode() == null ? (wasImage ? KnowledgeBase.MODE_TEXT_IMAGE : KnowledgeBase.MODE_TEXT)
                : req.contentMode().trim().toUpperCase();
        if (!KnowledgeBase.MODE_TEXT.equals(mode) && !KnowledgeBase.MODE_TEXT_IMAGE.equals(mode)) {
            throw new IllegalArgumentException("知识库模式只能是纯文字或图文关联");
        }
        kb.setContentMode(mode);
        if (req.imageRecognition() != null) {
            String r = req.imageRecognition().trim().toUpperCase();
            if (!Set.of("AUTO", FigureRecognizers.OCR, FigureRecognizers.VLM, FigureRecognizers.OCR_THEN_VLM).contains(r)) {
                throw new IllegalArgumentException("不认识的图片识别方式：" + req.imageRecognition());
            }
            kb.setImageRecognition("AUTO".equals(r) ? null : r);
        }
        kb.setImageRecognitionProviderId(blankToNull(req.providerId()));
        kb.setImageRecognitionModel(kb.getImageRecognitionProviderId() == null ? null : blankToNull(req.model()));
        if (req.imageLimit() != null && (req.imageLimit() < 1 || req.imageLimit() > 1000)) {
            throw new IllegalArgumentException("每个文档的图片上限在 1～1000 之间");
        }
        kb.setImageLimit(req.imageLimit());
        if (req.cloudAllowed() != null && req.cloudAllowed() != Boolean.TRUE.equals(kb.getCloudImageRecognitionAllowed())) {
            if (!actor.isSuperAdmin()) {
                throw new IllegalStateException("权限不足：只有超级管理员能修改「允许云端识图」");
            }
            kb.setCloudImageRecognitionAllowed(req.cloudAllowed());
            log.info("[审计] {} {}了知识库「{}」({}) 的云端识图", actor.getUsername(), req.cloudAllowed() ? "开启" : "关闭",
                    kb.getName(), kb.getId());
        }
        if (req.textRetrieval() != null) {
            kb.setImageTextRetrievalEnabled(req.textRetrieval());
        }
        if (req.descriptionRetrieval() != null) {
            kb.setImageDescriptionRetrievalEnabled(req.descriptionRetrieval());
        }
        if (req.vlmReview() != null) {
            kb.setFigureVlmReview(req.vlmReview());
        }
        boolean oldVector = Boolean.TRUE.equals(kb.getFigureVectorSearch());
        if (req.vectorSearch() != null) {
            kb.setFigureVectorSearch(req.vectorSearch());
        }
        if (req.vectorThreshold() != null) {
            double t = req.vectorThreshold();
            if (t < 0.05 || t > 0.95) {
                throw new IllegalArgumentException("以图检索的相似度门槛在 0.05～0.95 之间");
            }
            kb.setFigureVectorThreshold(Math.round(t * 100) / 100.0);
        }
        kbRepository.save(kb);
        boolean nowVector = Boolean.TRUE.equals(kb.getFigureVectorSearch());
        if (vectors != null && nowVector && !oldVector && kb.textImageMode()) {
            String id = kb.getId();
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            vectors.buildAsync(id);
                        }
                    });
        }
        boolean nowText = Boolean.TRUE.equals(kb.getImageTextRetrievalEnabled());
        boolean nowDesc = !Boolean.FALSE.equals(kb.getImageDescriptionRetrievalEnabled());
        List<KnowledgeFigure> figures = figureRepository.findByKnowledgeBaseId(kb.getId());
        if (!figures.isEmpty() && (wasImage != kb.textImageMode() || oldText != nowText || oldDesc != nowDesc)) {
            // 图片多时要逐张向量化，放到后台做；关闭开关时是删除，很快
            KnowledgeBase saved = kb;
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            pipeline.runAsync(() -> resyncDerived(saved, figures));
                        }
                    });
        }
        Map<String, Object> out = settingsView(kb, actor);
        long docsWithoutFigures = countDocumentsToExtract(kb);
        if (kb.textImageMode() && !wasImage && docsWithoutFigures > 0) {
            out.put("hint", "已有 " + docsWithoutFigures + " 个文档还没有提取图片，点「补处理图片」后才有配图");
        } else if (kb.textImageMode() && !plan(kb).available()) {
            out.put("hint", "没有可用的图片识别方式，只有带图注的图片会配图");
        }
        return out;
    }

    private FigureRecognizers.Plan plan(KnowledgeBase kb) {
        return recognizers.plan(kb);
    }

    private void resyncDerived(KnowledgeBase kb, List<KnowledgeFigure> figures) {
        Map<String, KnowledgeDocument> docs = new HashMap<>();
        for (KnowledgeFigure f : figures) {
            KnowledgeDocument doc = docs.computeIfAbsent(f.getDocumentId(), id -> documentRepository.findById(id).orElse(null));
            derived.sync(kb, doc, f);
        }
    }

    private long countDocumentsToExtract(KnowledgeBase kb) {
        Set<String> withFigures = new HashSet<>();
        for (Object[] row : figureRepository.countsByDocument(kb.getId())) {
            withFigures.add((String) row[0]);
        }
        return documentRepository.findByKnowledgeBaseId(kb.getId()).stream()
                .filter(d -> com.shimeta.rag.parser.FigureExtractor.supports(d.getName()))
                .filter(d -> !withFigures.contains(d.getId()))
                .count();
    }

    // ==================== 文档图片列表与管理 ====================

    /** 各文档的图片数、已关联数、排队识别数：documentId → 统计 */
    @Transactional(readOnly = true)
    public Map<String, Map<String, Long>> summary(String kbId, CurrentActor actor) {
        requireView(kbId, actor);
        Map<String, Map<String, Long>> out = new LinkedHashMap<>();
        Map<String, String> skipStats = new HashMap<>();
        Map<String, String> procStats = new HashMap<>();
        for (KnowledgeDocument d : documentRepository.findByKnowledgeBaseId(kbId)) {
            if (d.getFigureSkipStats() != null) {
                skipStats.put(d.getId(), d.getFigureSkipStats());
            }
            if (d.getFigureStats() != null) {
                procStats.put(d.getId(), d.getFigureStats());
            }
        }
        for (Object[] row : figureRepository.countsByDocument(kbId)) {
            String docId = (String) row[0];
            Map<String, Long> m = new LinkedHashMap<>();
            m.put("total", toLong(row[1]));
            m.put("linked", toLong(row[2]));
            m.put("pending", toLong(row[3]));
            m.put("review", row.length > 4 ? toLong(row[4]) : 0L);
            m.put("extracting", pipeline.isExtracting(docId) ? 1L : 0L);
            Map<String, Object> skip = FigureEvidence.read(skipStats.get(docId));
            if (skip != null) {
                for (String k : List.of("decorative", "tooSmall", "failed", "overLimit")) {
                    m.put(k, toLong(skip.get(k)));
                }
            }
            // 处理统计：取图耗时、识别调用次数（花钱的）、缓存命中、token、识别耗时、失败
            Map<String, Object> proc = FigureStats.read(procStats.get(docId));
            for (String k : List.of("extractMs", "recognizeCalls", "cacheHits", "tokens", "recognizeMs", "failed")) {
                if (proc.get(k) != null) {
                    m.put(k.equals("failed") ? "recognizeFailed" : k, toLong(proc.get(k)));
                }
            }
            out.put(docId, m);
        }
        // 还没有图片记录、正在排队提取的文档
        for (KnowledgeDocument d : documentRepository.findByKnowledgeBaseId(kbId)) {
            if (!out.containsKey(d.getId()) && pipeline.isExtracting(d.getId())) {
                out.put(d.getId(), Map.of("total", 0L, "linked", 0L, "pending", 0L, "review", 0L, "extracting", 1L));
            }
        }
        return out;
    }

    private static long toLong(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listDocumentFigures(String kbId, String documentId, CurrentActor actor) {
        requireView(kbId, actor);
        KnowledgeDocument doc = documentRepository.findById(documentId)
                .filter(d -> kbId.equals(d.getKnowledgeBaseId()))
                .orElseThrow(() -> new IllegalArgumentException("文档不存在"));
        List<KnowledgeFigure> figures = figureRepository.findByDocumentIdOrderByFigureNoAsc(doc.getId());
        List<String> ids = figures.stream().map(KnowledgeFigure::getId).toList();
        Map<String, List<KnowledgeChunkFigure>> linksByFigure = new HashMap<>();
        Set<String> chunkIds = new LinkedHashSet<>();
        if (!ids.isEmpty()) {
            for (KnowledgeChunkFigure l : linkRepository.findByFigureIdIn(ids)) {
                linksByFigure.computeIfAbsent(l.getFigureId(), k -> new ArrayList<>()).add(l);
                chunkIds.add(l.getChunkId());
            }
        }
        for (KnowledgeFigure f : figures) {
            Map<String, Object> ev = FigureEvidence.read(f.getLinkEvidence());
            if (ev != null && ev.get("candidates") instanceof List<?> cs) {
                for (Object c : cs) {
                    if (c instanceof Map<?, ?> cm && cm.get("chunkId") instanceof String id) {
                        chunkIds.add(id);
                    }
                }
            }
        }
        Map<String, KnowledgeDocumentChunkRepository.ChunkRow> rows = new HashMap<>();
        if (!chunkIds.isEmpty()) {
            for (var r : chunkRepository.findRowsByIdIn(chunkIds)) {
                rows.put(r.getId(), r);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (KnowledgeFigure f : figures) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", f.getId());
            m.put("figureNo", f.getFigureNo());
            m.put("pageNumber", f.getPageIndex() == null ? null : f.getPageIndex() + 1);
            m.put("sectionTitle", f.getSectionTitle());
            m.put("caption", f.getCaption());
            m.put("captionEdited", Boolean.TRUE.equals(f.getCaptionEdited()));
            m.put("width", f.getWidth());
            m.put("height", f.getHeight());
            m.put("sizeBytes", f.getSizeBytes());
            m.put("enabled", !Boolean.FALSE.equals(f.getEnabled()));
            m.put("recognitionStatus", f.getRecognitionStatus());
            m.put("linkStatus", f.getLinkStatus());
            m.put("recognizer", f.getRecognizer());
            m.put("recognizerModel", f.getRecognizerModel());
            m.put("recognizedText", f.getRecognizedText());
            m.put("description", f.getDescription());
            m.put("errorMessage", f.getErrorMessage());
            m.put("url", signer.contentUrl(f.getId()));
            m.put("thumbnailUrl", f.getThumbnailKey() == null ? signer.contentUrl(f.getId()) : signer.thumbnailUrl(f.getId()));
            List<Map<String, Object>> linkViews = new ArrayList<>();
            for (KnowledgeChunkFigure l : linksByFigure.getOrDefault(f.getId(), List.of())) {
                var r = rows.get(l.getChunkId());
                Map<String, Object> lv = new LinkedHashMap<>();
                lv.put("chunkId", l.getChunkId());
                lv.put("relationType", l.getRelationType());
                lv.put("score", l.getMatchScore());
                lv.put("chunkNo", r == null || r.getChunkIndex() == null ? null : r.getChunkIndex() + 1);
                lv.put("contextTitle", r == null ? null : r.getContextTitle());
                lv.put("snippet", r == null || r.getContent() == null ? null
                        : r.getContent().length() > 120 ? r.getContent().substring(0, 120) + "…" : r.getContent());
                linkViews.add(lv);
            }
            m.put("links", linkViews);
            m.put("linkReview", f.getLinkReview());
            m.put("decidedBy", f.getDecidedBy());
            m.put("version", f.getUpdatedAt() == null ? null : f.getUpdatedAt().toString());
            m.put("canUndo", FigureEvidence.previous(f) != null);
            m.put("decidedAt", f.getDecidedAt() == null ? null : f.getDecidedAt().toString());
            m.put("evidence", evidenceView(f, rows));
            out.add(m);
        }
        return out;
    }

    private static final Map<String, String> RULE_TEXT = Map.of("TEXT_NEAR", "按位置，图里文字校正", "BEFORE", "按紧前正文",
            "AFTER", "按紧后正文", "TEXT", "按图里文字", "CAPTION", "按图注", "MANUAL", "人工", "NONE", "未关联");
    private static final Map<String, String> SOURCE_TEXT = Map.of("BEFORE", "紧前", "AFTER", "紧后", "TEXT", "文字",
            "CAPTION", "图注", "MANUAL", "人工", "SUGGEST", "建议");
    private static final Map<String, String> RELATION_TEXT = Map.of("CAPTION", "图注", "OCR", "OCR", "VLM", "模型识别",
            "MANUAL", "手动", "POSITION", "按位置", "VLM_REVIEW", "模型复核");
    private static final Map<String, String> REC_TEXT = Map.of("NONE", "未识别", "PENDING", "识别中", "TEXT", "有文字",
            "NO_TEXT", "无文字", "FAILED", "识别失败", "SKIPPED", "已跳过");
    private static final Map<String, String> LINK_TEXT = Map.of("LINKED", "已关联", "PENDING", "处理中",
            "NO_CAPTION_NO_RECOGNIZER", "无图注、无识别方式", "NO_TEXT", "未识别到文字", "NO_MATCH", "未匹配",
            "SKIPPED_LIMIT", "超出上限", "FAILED", "识别失败", "MANUAL_NONE", "已手动取消关联");
    private static final Map<String, String> REVIEW_TEXT = Map.of(FigureMatcher.REVIEW_NO_BEFORE, "找不到紧前正文",
            FigureMatcher.REVIEW_SPLIT, "两段交界", FigureMatcher.REVIEW_REMAP, "重建后人工关联没找回");

    /**
     * 逐页对照表（CSV，Excel 可直接打开）：每张图一行，按页码、页内位置排，列出位置、前后文字、当前关联、依据和候选，
     * 便于逐页核对和标注。识别文字截前 200 字。
     */
    @Transactional(readOnly = true)
    public byte[] exportDocumentFigures(String kbId, String documentId, CurrentActor actor) {
        List<Map<String, Object>> views = listDocumentFigures(kbId, documentId, actor);
        Map<String, KnowledgeFigure> byId = new HashMap<>();
        for (KnowledgeFigure f : figureRepository.findByDocumentIdOrderByFigureNoAsc(documentId)) {
            byId.put(f.getId(), f);
        }
        List<Map<String, Object>> rows = new ArrayList<>(views);
        rows.sort((a, b) -> {
            KnowledgeFigure x = byId.get((String) a.get("id"));
            KnowledgeFigure y = byId.get((String) b.get("id"));
            int px = x == null || x.getPageIndex() == null ? Integer.MAX_VALUE : x.getPageIndex();
            int py = y == null || y.getPageIndex() == null ? Integer.MAX_VALUE : y.getPageIndex();
            if (px != py) {
                return Integer.compare(px, py);
            }
            double tx = x == null || x.getPosTop() == null ? 0 : x.getPosTop();
            double ty = y == null || y.getPosTop() == null ? 0 : y.getPosTop();
            return tx != ty ? Double.compare(tx, ty)
                    : Integer.compare((Integer) a.get("figureNo"), (Integer) b.get("figureNo"));
        });
        StringBuilder sb = new StringBuilder("\uFEFF图片编号,页码,页内位置,宽,高,章节,图注,紧前正文,紧后正文,识别状态,关联状态,待确认,关联依据,"
                + "当前关联分块,候选分块,说明,启用,识别文字\n");
        for (Map<String, Object> v : rows) {
            KnowledgeFigure f = byId.get((String) v.get("id"));
            StringBuilder links = new StringBuilder();
            if (v.get("links") instanceof List<?> ls) {
                for (Object o : ls) {
                    if (o instanceof Map<?, ?> l) {
                        links.append(links.isEmpty() ? "" : "；").append('#').append(l.get("chunkNo") == null ? "?" : l.get("chunkNo"))
                                .append(' ').append(RELATION_TEXT.getOrDefault(String.valueOf(l.get("relationType")), String.valueOf(l.get("relationType"))));
                    }
                }
            }
            StringBuilder cands = new StringBuilder();
            String rule = "";
            String notes = "";
            if (v.get("evidence") instanceof Map<?, ?> ev) {
                rule = RULE_TEXT.getOrDefault(String.valueOf(ev.get("rule")), ev.get("rule") == null ? "" : String.valueOf(ev.get("rule")));
                if (ev.get("candidates") instanceof List<?> cs) {
                    for (Object o : cs) {
                        if (o instanceof Map<?, ?> c) {
                            cands.append(cands.isEmpty() ? "" : "；").append('#').append(c.get("chunkNo") == null ? "?" : c.get("chunkNo"))
                                    .append(' ').append(SOURCE_TEXT.getOrDefault(String.valueOf(c.get("source")), String.valueOf(c.get("source"))));
                            if (c.get("score") instanceof Number n) {
                                cands.append(String.format(" %.2f", n.doubleValue()));
                            }
                        }
                    }
                }
                if (ev.get("notes") instanceof List<?> ns) {
                    notes = String.join("；", ns.stream().map(String::valueOf).toList());
                }
            }
            String text = f == null || f.getRecognizedText() == null ? "" : f.getRecognizedText();
            sb.append(v.get("figureNo")).append(',')
                    .append(v.get("pageNumber") == null ? "" : v.get("pageNumber")).append(',')
                    .append(f == null || f.getPosTop() == null ? "" : Math.round(f.getPosTop() * 100) + "%").append(',')
                    .append(v.get("width") == null ? "" : v.get("width")).append(',')
                    .append(v.get("height") == null ? "" : v.get("height")).append(',')
                    .append(csv(v.get("sectionTitle"))).append(',')
                    .append(csv(v.get("caption"))).append(',')
                    .append(csv(f == null ? null : f.getAnchorBefore())).append(',')
                    .append(csv(f == null ? null : f.getAnchorAfter())).append(',')
                    .append(csv(REC_TEXT.getOrDefault(String.valueOf(v.get("recognitionStatus")), String.valueOf(v.get("recognitionStatus"))))).append(',')
                    .append(csv(LINK_TEXT.getOrDefault(String.valueOf(v.get("linkStatus")), String.valueOf(v.get("linkStatus"))))).append(',')
                    .append(csv(v.get("linkReview") == null ? "" : REVIEW_TEXT.getOrDefault(String.valueOf(v.get("linkReview")), String.valueOf(v.get("linkReview"))))).append(',')
                    .append(csv(rule)).append(',')
                    .append(csv(links)).append(',')
                    .append(csv(cands)).append(',')
                    .append(csv(notes)).append(',')
                    .append(Boolean.TRUE.equals(v.get("enabled")) ? "是" : "否").append(',')
                    .append(csv(text.length() > 200 ? text.substring(0, 200) + "…" : text)).append('\n');
        }
        return sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** CSV 单元格：有逗号、引号、换行时加引号；以 = + - @ 开头时前面加单引号，防止 Excel 当公式执行 */
    static String csv(Object value) {
        String s = value == null ? "" : String.valueOf(value);
        if (!s.isEmpty() && "=+-@".indexOf(s.charAt(0)) >= 0) {
            s = "'" + s;
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            s = "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    /** 别人在你打开之后改过这张图（或刚识别完）：不覆盖，让你刷新后再改 */
    static void checkVersion(KnowledgeFigure f, String version) {
        if (version == null || version.isBlank() || f.getUpdatedAt() == null) {
            return;
        }
        if (!version.equals(f.getUpdatedAt().toString())) {
            String who = f.getDecidedBy() == null ? "" : "（最近由 " + f.getDecidedBy() + " 处理）";
            throw new IllegalArgumentException("这张图刚被改过" + who + "，请刷新后再操作");
        }
    }

    /** 人工改关联前记下当前关联，「撤销上一步」用 */
    private void snapshotLinks(KnowledgeFigure f) {
        List<Map<String, Object>> links = new ArrayList<>();
        for (KnowledgeChunkFigure l : linkRepository.findByFigureIdIn(List.of(f.getId()))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("chunkId", l.getChunkId());
            m.put("relationType", l.getRelationType());
            m.put("matchScore", l.getMatchScore());
            m.put("head", l.getChunkHead());
            m.put("tail", l.getChunkTail());
            m.put("by", l.getDecidedBy());
            m.put("at", l.getDecidedAt() == null ? null : l.getDecidedAt().toString());
            links.add(m);
        }
        Map<String, Object> prev = new LinkedHashMap<>();
        prev.put("links", links);
        prev.put("linkStatus", f.getLinkStatus());
        prev.put("linkReview", f.getLinkReview());
        prev.put("caption", f.getCaption());
        prev.put("captionEdited", Boolean.TRUE.equals(f.getCaptionEdited()));
        FigureEvidence.putPrevious(f, prev);
    }

    /**
     * 撤销上一步人工修改（关联、取消关联、确认、改图注）：恢复修改前的关联、状态和图注。
     * 撤销本身也记一步，再点一次就是重做。
     */
    @Transactional
    public Map<String, Object> undo(String kbId, String figureId, String version, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        KnowledgeFigure f = figureRepository.findById(figureId)
                .filter(x -> kbId.equals(x.getKnowledgeBaseId()))
                .orElseThrow(() -> new IllegalArgumentException("图片不存在"));
        checkVersion(f, version);
        Map<String, Object> prev = FigureEvidence.previous(f);
        if (prev == null) {
            throw new IllegalArgumentException("没有可以撤销的修改");
        }
        snapshotLinks(f);
        linkRepository.deleteAll(linkRepository.findByFigureIdIn(List.of(figureId)));
        linkRepository.flush();
        Set<String> alive = new HashSet<>();
        pipeline.chunkTexts(f.getChunkDocumentId()).forEach(c -> alive.add(c.id()));
        int restored = 0;
        if (prev.get("links") instanceof List<?> ls) {
            for (Object o : ls) {
                if (!(o instanceof Map<?, ?> m) || !(m.get("chunkId") instanceof String cid) || !alive.contains(cid)) {
                    continue;
                }
                KnowledgeChunkFigure l = new KnowledgeChunkFigure(cid, figureId, String.valueOf(m.get("relationType")),
                        m.get("matchScore") instanceof Number n ? n.doubleValue() : null);
                l.setChunkHead(m.get("head") == null ? null : String.valueOf(m.get("head")));
                l.setChunkTail(m.get("tail") == null ? null : String.valueOf(m.get("tail")));
                l.setDecidedBy(m.get("by") == null ? null : String.valueOf(m.get("by")));
                l.setDecidedAt(m.get("at") == null ? null : LocalDateTime.parse(String.valueOf(m.get("at"))));
                linkRepository.save(l);
                restored++;
            }
        }
        String status = prev.get("linkStatus") == null ? null : String.valueOf(prev.get("linkStatus"));
        f.setLinkStatus(restored > 0 ? KnowledgeFigure.LINK_LINKED
                : KnowledgeFigure.LINK_LINKED.equals(status) || status == null ? KnowledgeFigure.LINK_NO_MATCH : status);
        f.setLinkReview(prev.get("linkReview") == null ? null : String.valueOf(prev.get("linkReview")));
        f.setCaption(prev.get("caption") == null ? null : String.valueOf(prev.get("caption")));
        f.setCaptionEdited(Boolean.TRUE.equals(prev.get("captionEdited")));
        f.setDecidedBy(actorId(actor));
        f.setDecidedAt(LocalDateTime.now());
        figureRepository.save(f);
        KnowledgeDocument doc = documentRepository.findById(f.getDocumentId()).orElse(null);
        derived.sync(kb, doc, f);
        return Map.of("id", f.getId(), "linkStatus", f.getLinkStatus(), "links", restored);
    }

    private Map<String, String> chunkContents(java.util.Collection<String> ids) {
        Map<String, String> out = new HashMap<>();
        if (ids == null || ids.isEmpty()) {
            return out;
        }
        for (var r : chunkRepository.findRowsByIdIn(new LinkedHashSet<>(ids))) {
            out.put(r.getId(), r.getContent());
        }
        return out;
    }

    /** 人工决定记操作人的用户名（看得懂），没有时记用户 ID */
    private static String actorId(CurrentActor actor) {
        if (actor == null) {
            return null;
        }
        String name = actor.getUsername() != null && !actor.getUsername().isBlank() ? actor.getUsername() : actor.getUserId();
        return name != null && name.length() > 64 ? name.substring(0, 64) : name;
    }

    /** 关联依据：规则、候选分块（带序号和摘要）、说明 */
    private static Map<String, Object> evidenceView(KnowledgeFigure f, Map<String, KnowledgeDocumentChunkRepository.ChunkRow> rows) {
        Map<String, Object> ev = FigureEvidence.read(f.getLinkEvidence());
        if (ev == null) {
            return null;
        }
        List<Map<String, Object>> cands = new ArrayList<>();
        if (ev.get("candidates") instanceof List<?> cs) {
            for (Object c : cs) {
                if (!(c instanceof Map<?, ?> cm) || !(cm.get("chunkId") instanceof String id)) {
                    continue;
                }
                var r = rows.get(id);
                Map<String, Object> v = new LinkedHashMap<>();
                v.put("chunkId", id);
                v.put("source", cm.get("source"));
                v.put("score", cm.get("score"));
                v.put("exists", r != null);
                v.put("chunkNo", r == null || r.getChunkIndex() == null ? null : r.getChunkIndex() + 1);
                v.put("contextTitle", r == null ? null : r.getContextTitle());
                v.put("snippet", r == null || r.getContent() == null ? null
                        : r.getContent().length() > 160 ? r.getContent().substring(0, 160) + "…" : r.getContent());
                cands.add(v);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rule", ev.get("rule"));
        out.put("candidates", cands);
        out.put("notes", ev.get("notes") instanceof List<?> n ? n : List.of());
        return out;
    }

    /** enabled、caption、chunkIds（手动关联，空列表表示清除手动关联）为空时不改 */
    /** version：打开时看到的 updatedAt，用来发现别人同时改过；为空不检查 */
    public record FigurePatch(Boolean enabled, String caption, List<String> chunkIds, String version) {
        public FigurePatch(Boolean enabled, String caption, List<String> chunkIds) {
            this(enabled, caption, chunkIds, null);
        }
    }

    @Transactional
    public Map<String, Object> patch(String kbId, String figureId, FigurePatch req, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        KnowledgeFigure f = figureRepository.findById(figureId)
                .filter(x -> kbId.equals(x.getKnowledgeBaseId()))
                .orElseThrow(() -> new IllegalArgumentException("图片不存在"));
        checkVersion(f, req.version());
        if (req.caption() != null || req.chunkIds() != null) {
            snapshotLinks(f);
        }
        KnowledgeDocument doc = documentRepository.findById(f.getDocumentId()).orElse(null);
        if (req.enabled() != null) {
            f.setEnabled(req.enabled());
        }
        List<FigureMatcher.ChunkText> chunks = null;
        if (req.caption() != null) {
            String caption = req.caption().strip();
            f.setCaption(caption.isEmpty() ? null : caption.length() > 200 ? caption.substring(0, 200) : caption);
            f.setCaptionEdited(true);
            linkRepository.deleteAutoLinks(figureId);
            chunks = pipeline.chunkTexts(f.getChunkDocumentId());
            Map<String, Integer> numberCounts = FigureMatcher.figureNumberCounts(figureRepository
                    .findByDocumentIdOrderByFigureNoAsc(f.getDocumentId()).stream().map(KnowledgeFigure::getCaption).toList());
            boolean unique = FigureMatcher.figureNumber(f.getCaption()).map(n -> numberCounts.getOrDefault(n, 0) <= 1).orElse(true);
            List<String> hits = FigureMatcher.captionMatches(f.getCaption(), chunks, f.getPageIndex(), unique);
            for (String chunkId : hits) {
                linkRepository.save(new KnowledgeChunkFigure(chunkId, figureId, KnowledgeChunkFigure.CAPTION, 1.0));
            }
        }
        if (req.chunkIds() != null) {
            Set<String> allowed = new HashSet<>();
            if (chunks == null) {
                chunks = pipeline.chunkTexts(f.getChunkDocumentId());
            }
            chunks.forEach(c -> allowed.add(c.id()));
            linkRepository.deleteManualLinks(figureId);
            Map<String, String> content = chunkContents(req.chunkIds());
            LocalDateTime now = LocalDateTime.now();
            for (String chunkId : new LinkedHashSet<>(req.chunkIds())) {
                if (!allowed.contains(chunkId)) {
                    throw new IllegalArgumentException("只能关联到本文档已启用的切片");
                }
                linkRepository.save(new KnowledgeChunkFigure(chunkId, figureId, KnowledgeChunkFigure.MANUAL, 1.0)
                        .decided(content.get(chunkId), actorId(actor), now));
            }
            f.setDecidedBy(actorId(actor));
            f.setDecidedAt(now);
        }
        if (req.caption() != null || req.chunkIds() != null) {
            f.setLinkReview(null);
        }
        linkRepository.flush();
        boolean linked = !linkRepository.findByFigureIdIn(List.of(figureId)).isEmpty();
        if (linked) {
            f.setLinkStatus(KnowledgeFigure.LINK_LINKED);
        } else if (KnowledgeFigure.LINK_LINKED.equals(f.getLinkStatus())) {
            f.setLinkStatus(KnowledgeFigure.LINK_NO_MATCH);
        }
        figureRepository.save(f);
        derived.sync(kb, doc, f);
        return Map.of("id", f.getId(), "linkStatus", f.getLinkStatus(), "enabled", !Boolean.FALSE.equals(f.getEnabled()));
    }

    /**
     * 取消一张图和一个分块的关联（图注、识别、手动关联都可以取消）。取消后这张图改由人工管理：
     * 剩下的关联都记为手动，以后补处理、重新比对都不会再自动关联回来。
     */
    @Transactional
    public Map<String, Object> unlink(String kbId, String figureId, String chunkId, CurrentActor actor) {
        return unlink(kbId, figureId, chunkId, null, actor);
    }

    @Transactional
    public Map<String, Object> unlink(String kbId, String figureId, String chunkId, String version, CurrentActor actor) {
        requireManage(kbId, actor);
        KnowledgeFigure f = figureRepository.findById(figureId)
                .filter(x -> kbId.equals(x.getKnowledgeBaseId()))
                .orElseThrow(() -> new IllegalArgumentException("图片不存在"));
        checkVersion(f, version);
        snapshotLinks(f);
        List<KnowledgeChunkFigure> links = linkRepository.findByFigureIdIn(List.of(figureId));
        Map<String, String> content = chunkContents(links.stream().map(KnowledgeChunkFigure::getChunkId).toList());
        LocalDateTime now = LocalDateTime.now();
        int left = 0;
        for (KnowledgeChunkFigure l : links) {
            if (l.getChunkId().equals(chunkId)) {
                linkRepository.delete(l);
            } else {
                if (!KnowledgeChunkFigure.MANUAL.equals(l.getRelationType()) || l.getChunkHead() == null) {
                    l.setRelationType(KnowledgeChunkFigure.MANUAL);
                    l.decided(content.get(l.getChunkId()), actorId(actor), now);
                }
                linkRepository.save(l);
                left++;
            }
        }
        f.setDecidedBy(actorId(actor));
        f.setDecidedAt(now);
        f.setLinkStatus(left > 0 ? KnowledgeFigure.LINK_LINKED : KnowledgeFigure.LINK_MANUAL_NONE);
        f.setLinkReview(null);
        figureRepository.save(f);
        return Map.of("id", f.getId(), "linkStatus", f.getLinkStatus(), "links", left);
    }

    /** 把一张图手动关联到本文档的一个分块（已关联时改为手动） */
    @Transactional
    public Map<String, Object> link(String kbId, String figureId, String chunkId, CurrentActor actor) {
        return link(kbId, figureId, chunkId, false, null, actor);
    }

    /**
     * replace 为 true：确认图片就属于这一段（待确认里选定候选），其余关联删掉。
     * 人工确认后清掉「待确认」，以后补处理、重新比对都不再改动。
     */
    @Transactional
    public Map<String, Object> link(String kbId, String figureId, String chunkId, boolean replace, String version, CurrentActor actor) {
        requireManage(kbId, actor);
        KnowledgeFigure f = figureRepository.findById(figureId)
                .filter(x -> kbId.equals(x.getKnowledgeBaseId()))
                .orElseThrow(() -> new IllegalArgumentException("图片不存在"));
        checkVersion(f, version);
        snapshotLinks(f);
        boolean inDoc = pipeline.chunkTexts(f.getChunkDocumentId()).stream().anyMatch(c -> c.id().equals(chunkId));
        if (!inDoc) {
            throw new IllegalArgumentException("只能关联到同一文档里已启用的分块");
        }
        List<KnowledgeChunkFigure> current = linkRepository.findByFigureIdIn(List.of(figureId));
        if (replace) {
            List<KnowledgeChunkFigure> others = current.stream().filter(l -> !l.getChunkId().equals(chunkId)).toList();
            if (!others.isEmpty()) {
                linkRepository.deleteAll(others);
                linkRepository.flush();
            }
        }
        KnowledgeChunkFigure existing = current.stream()
                .filter(l -> l.getChunkId().equals(chunkId)).findFirst().orElse(null);
        String content = chunkContents(List.of(chunkId)).get(chunkId);
        LocalDateTime now = LocalDateTime.now();
        if (existing == null) {
            linkRepository.save(new KnowledgeChunkFigure(chunkId, figureId, KnowledgeChunkFigure.MANUAL, 1.0)
                    .decided(content, actorId(actor), now));
        } else {
            existing.setRelationType(KnowledgeChunkFigure.MANUAL);
            existing.decided(content, actorId(actor), now);
            linkRepository.save(existing);
        }
        f.setDecidedBy(actorId(actor));
        f.setDecidedAt(now);
        f.setLinkStatus(KnowledgeFigure.LINK_LINKED);
        f.setLinkReview(null);
        figureRepository.save(f);
        return Map.of("id", f.getId(), "linkStatus", f.getLinkStatus());
    }

    public record VisionReviewRequest(String documentId, Boolean confirm) {
    }

    /**
     * 视觉模型复核待确认的图。confirm 为 false 时只估算：要复核几张（每张调用一次模型）、用哪个模型；
     * 为 true 时排到后台做。只处理待确认、有候选、还没复核过的图。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> visionReview(String kbId, VisionReviewRequest req, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        if (visionReview == null) {
            throw new IllegalArgumentException("视觉复核不可用");
        }
        List<String> reasons = new ArrayList<>();
        FigureRecognizers.Recognizer r = recognizers.reviewer(kb, reasons);
        List<KnowledgeFigure> targets = visionReview.targets(kbId, req == null ? null : req.documentId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("figures", targets.size());
        out.put("calls", targets.size());
        out.put("reviewer", r == null ? null : Map.of("model", r.model(), "cloud", r.cloud()));
        out.put("reason", r == null ? String.join("；", reasons) : null);
        if (req != null && Boolean.TRUE.equals(req.confirm())) {
            if (r == null) {
                throw new IllegalArgumentException("没有可用的多模态模型：" + String.join("；", reasons));
            }
            List<String> ids = targets.stream().map(KnowledgeFigure::getId).toList();
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            visionReview.enqueue(ids);
                        }
                    });
            out.put("queued", ids.size());
        }
        return out;
    }

    /**
     * 批量确认待确认图的当前关联：每张图现有的关联都改为人工确认，清掉待确认。没有关联的（重建后没找回的）跳过。
     * 返回确认了几张、跳过几张。
     */
    @Transactional
    public Map<String, Object> confirmCurrent(String kbId, List<String> figureIds, CurrentActor actor) {
        requireManage(kbId, actor);
        if (figureIds == null || figureIds.isEmpty()) {
            return Map.of("confirmed", 0, "skipped", 0);
        }
        if (figureIds.size() > 500) {
            throw new IllegalArgumentException("一次最多确认 500 张");
        }
        List<KnowledgeFigure> figures = figureRepository.findAllById(new LinkedHashSet<>(figureIds)).stream()
                .filter(f -> kbId.equals(f.getKnowledgeBaseId())).toList();
        Map<String, List<KnowledgeChunkFigure>> links = new HashMap<>();
        for (KnowledgeChunkFigure l : linkRepository.findByFigureIdIn(figures.stream().map(KnowledgeFigure::getId).toList())) {
            links.computeIfAbsent(l.getFigureId(), k -> new ArrayList<>()).add(l);
        }
        Map<String, String> content = chunkContents(links.values().stream().flatMap(List::stream).map(KnowledgeChunkFigure::getChunkId).toList());
        LocalDateTime now = LocalDateTime.now();
        int confirmed = 0;
        int skipped = 0;
        for (KnowledgeFigure f : figures) {
            List<KnowledgeChunkFigure> ls = links.getOrDefault(f.getId(), List.of());
            if (ls.isEmpty() || f.getLinkReview() == null) {
                skipped++;
                continue;
            }
            for (KnowledgeChunkFigure l : ls) {
                l.setRelationType(KnowledgeChunkFigure.MANUAL);
                l.decided(content.get(l.getChunkId()), actorId(actor), now);
                linkRepository.save(l);
            }
            f.setLinkReview(null);
            f.setDecidedBy(actorId(actor));
            f.setDecidedAt(now);
            figureRepository.save(f);
            confirmed++;
        }
        return Map.of("confirmed", confirmed, "skipped", skipped);
    }

    /** 原页预览：渲染时的分辨率；整页最大边长 */
    static final float PREVIEW_DPI = 110f;

    /**
     * PDF 原页预览：把图片所在页渲染成 PNG，图片所在的上下范围用蓝色半透明带框出（只记了上下边，所以框整行宽）。
     * 只支持 PDF；没有页码或位置时返回 null。
     */
    @Transactional(readOnly = true)
    public byte[] pagePreview(String kbId, String figureId, CurrentActor actor) {
        requireView(kbId, actor);
        KnowledgeFigure f = figureRepository.findById(figureId)
                .filter(x -> kbId.equals(x.getKnowledgeBaseId()))
                .orElseThrow(() -> new IllegalArgumentException("图片不存在"));
        KnowledgeDocument doc = documentRepository.findById(f.getDocumentId()).orElse(null);
        if (doc == null || f.getPageIndex() == null || doc.getObjectKey() == null
                || doc.getName() == null || !doc.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) {
            return null;
        }
        try (InputStream in = storage.getObject(doc.getObjectKey());
             var pdf = org.apache.pdfbox.Loader.loadPDF(in.readAllBytes())) {
            if (f.getPageIndex() < 0 || f.getPageIndex() >= pdf.getNumberOfPages()) {
                return null;
            }
            java.awt.image.BufferedImage img = new org.apache.pdfbox.rendering.PDFRenderer(pdf)
                    .renderImageWithDPI(f.getPageIndex(), PREVIEW_DPI, org.apache.pdfbox.rendering.ImageType.RGB);
            if (f.getPosTop() != null && f.getPosBottom() != null) {
                int h = img.getHeight();
                int y1 = (int) Math.max(0, Math.min(f.getPosTop(), f.getPosBottom()) * h) - 4;
                int y2 = (int) Math.min(h, Math.max(f.getPosTop(), f.getPosBottom()) * h) + 4;
                java.awt.Graphics2D g = img.createGraphics();
                g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
                g.setColor(new java.awt.Color(59, 130, 246, 46));
                g.fillRect(2, Math.max(0, y1), img.getWidth() - 4, Math.max(1, y2 - y1));
                g.setColor(new java.awt.Color(37, 99, 235, 220));
                g.setStroke(new java.awt.BasicStroke(3f));
                g.drawRect(2, Math.max(0, y1), img.getWidth() - 5, Math.max(1, y2 - y1));
                g.dispose();
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(img, "png", out);
            return out.toByteArray();
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("读取原文失败：" + e.getMessage());
        }
    }

    /**
     * 取消后台任务：排队或正在取图的文档放弃这次取图（旧图片保留），排队识别的图不再识别（状态改回未识别，
     * 之后可再点补处理）。documentId 为空时取消整个知识库的。正在调用模型的那一张会做完。
     */
    @Transactional
    public Map<String, Object> cancelTasks(String kbId, String documentId, CurrentActor actor) {
        requireManage(kbId, actor);
        List<KnowledgeDocument> docs = documentRepository.findByKnowledgeBaseId(kbId).stream()
                .filter(d -> documentId == null || documentId.equals(d.getId())).toList();
        int extract = pipeline.cancel(docs.stream().map(KnowledgeDocument::getId).toList());
        int recognize = 0;
        for (KnowledgeFigure f : figureRepository.findByKnowledgeBaseId(kbId)) {
            if (KnowledgeFigure.REC_PENDING.equals(f.getRecognitionStatus())
                    && (documentId == null || documentId.equals(f.getDocumentId()))) {
                f.setRecognitionStatus(KnowledgeFigure.REC_NONE);
                if (KnowledgeFigure.LINK_PENDING.equals(f.getLinkStatus())) {
                    f.setLinkStatus(KnowledgeFigure.LINK_NO_MATCH);
                }
                figureRepository.save(f);
                recognize++;
            }
        }
        return Map.of("extract", extract, "recognize", recognize);
    }

    /**
     * 补处理 / 重新识别。scope：FIGURE（一张，强制重新识别）、DOCUMENT（一个文档）、PENDING（补处理：
     * 还没提取图片的文档先提取，没关联也没识别过的图排队识别，有结果的补关联和派生切片）、ALL（全部重新识别，复用缓存）。
     * confirm 为 false 时只估算，不执行。
     */
    public record RecognizeRequest(String scope, String figureId, String documentId, Boolean confirm) {
    }

    @Transactional
    public Map<String, Object> recognize(String kbId, RecognizeRequest req, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        if (!kb.textImageMode()) {
            throw new IllegalArgumentException("知识库是纯文字模式，先在「图文设置」里切换到图文关联");
        }
        String scope = req.scope() == null ? "PENDING" : req.scope().trim().toUpperCase();
        FigureRecognizers.Plan plan = recognizers.plan(kb);
        List<KnowledgeFigure> targets = new ArrayList<>();
        List<KnowledgeDocument> toExtract = new ArrayList<>();
        switch (scope) {
            case "FIGURE" -> targets.add(figureRepository.findById(req.figureId() == null ? "" : req.figureId())
                    .filter(x -> kbId.equals(x.getKnowledgeBaseId()))
                    .orElseThrow(() -> new IllegalArgumentException("图片不存在")));
            case "DOCUMENT" -> targets.addAll(figureRepository.findByDocumentIdOrderByFigureNoAsc(
                    req.documentId() == null ? "" : req.documentId()).stream()
                    .filter(x -> kbId.equals(x.getKnowledgeBaseId())).toList());
            case "ALL" -> targets.addAll(figureRepository.findByKnowledgeBaseId(kbId));
            // 只重试识别失败的图（可限定一个文档）
            case "FAILED" -> targets.addAll(figureRepository.findByKnowledgeBaseId(kbId).stream()
                    .filter(x -> KnowledgeFigure.REC_FAILED.equals(x.getRecognitionStatus()))
                    .filter(x -> req.documentId() == null || req.documentId().equals(x.getDocumentId())).toList());
            case "PENDING" -> {
                Set<String> withFigures = new HashSet<>();
                for (KnowledgeFigure f : figureRepository.findByKnowledgeBaseId(kbId)) {
                    withFigures.add(f.getDocumentId());
                    boolean done = KnowledgeFigure.REC_TEXT.equals(f.getRecognitionStatus())
                            || KnowledgeFigure.REC_NO_TEXT.equals(f.getRecognitionStatus());
                    boolean linked = KnowledgeFigure.LINK_LINKED.equals(f.getLinkStatus());
                    if (!done && (!linked || Boolean.TRUE.equals(kb.getImageTextRetrievalEnabled()))
                            && !KnowledgeFigure.REC_PENDING.equals(f.getRecognitionStatus())) {
                        targets.add(f);
                    } else if (done) {
                        targets.add(f);
                    }
                }
                // 2.2.0 第一版取的图没有位置信息：重新取一次图（不重建文字，识别结果和人工决定沿用）
                Set<String> noPosition = new HashSet<>();
                if (pipeline.positionLinkEnabled()) {
                    for (KnowledgeFigure f : figureRepository.findByKnowledgeBaseId(kbId)) {
                        if (f.getAnchorBefore() == null && f.getAnchorAfter() == null && f.getPosTop() == null) {
                            noPosition.add(f.getDocumentId());
                        }
                    }
                }
                for (KnowledgeDocument d : documentRepository.findByKnowledgeBaseId(kbId)) {
                    if (com.shimeta.rag.parser.FigureExtractor.supports(d.getName())
                            && (!withFigures.contains(d.getId()) || noPosition.contains(d.getId()))) {
                        toExtract.add(d);
                    }
                }
                if (!noPosition.isEmpty()) {
                    targets.removeIf(f -> noPosition.contains(f.getDocumentId()));
                }
            }
            default -> throw new IllegalArgumentException("不认识的范围：" + req.scope());
        }
        boolean force = "FIGURE".equals(scope);
        FigureRecognizers.Recognizer primary = plan.primary();
        int cached = 0;
        int calls = 0;
        int reuse = 0;
        List<KnowledgeFigure> needCall = new ArrayList<>();
        for (KnowledgeFigure f : targets) {
            boolean done = KnowledgeFigure.REC_TEXT.equals(f.getRecognitionStatus())
                    || KnowledgeFigure.REC_NO_TEXT.equals(f.getRecognitionStatus());
            if ("PENDING".equals(scope) && done) {
                reuse++;
                continue;
            }
            needCall.add(f);
            boolean hit = !force && primary != null && cacheRepository.findBySha256AndRecognizerAndRecognizerModelAndPromptVersion(
                    f.getSha256(), primary.kind(), FigureRecognitionQueue.truncate(primary.model(), 200),
                    primary.promptVersion()).isPresent();
            if (hit) {
                cached++;
            } else {
                calls++;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("figures", targets.size());
        out.put("documentsToExtract", toExtract.size());
        out.put("cached", cached);
        out.put("calls", primary == null ? 0 : calls);
        out.put("reuse", reuse);
        out.put("recognizer", primary == null ? null : Map.of("kind", primary.kind(), "model", primary.model(), "cloud", primary.cloud()));
        out.put("recognizerReason", plan.reason());
        if (!Boolean.TRUE.equals(req.confirm())) {
            return out;
        }
        if (!plan.available() && !needCall.isEmpty() && toExtract.isEmpty() && reuse == 0) {
            throw new IllegalArgumentException(plan.reason() == null ? "没有可用的图片识别方式" : plan.reason());
        }
        List<String> queueIds = new ArrayList<>();
        for (KnowledgeFigure f : needCall) {
            if (!plan.available()) {
                break;
            }
            if (force && primary != null) {
                cacheRepository.findBySha256AndRecognizerAndRecognizerModelAndPromptVersion(f.getSha256(), primary.kind(),
                        FigureRecognitionQueue.truncate(primary.model(), 200), primary.promptVersion())
                        .ifPresent(cacheRepository::delete);
            }
            f.setRecognitionStatus(KnowledgeFigure.REC_PENDING);
            f.setErrorMessage(null);
            figureRepository.save(f);
            queueIds.add(f.getId());
        }
        List<KnowledgeFigure> reuseList = "PENDING".equals(scope) ? targets.stream().filter(f -> !needCall.contains(f)).toList() : List.of();
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        // 提交之后不能再在这个线程里写库（还挂着已提交的事务），都交给后台线程
                        queue.enqueue(queueIds);
                        if (!reuseList.isEmpty()) {
                            pipeline.runAsync(() -> {
                                Map<String, List<FigureMatcher.ChunkText>> chunksByDoc = new HashMap<>();
                                Set<String> docs = new LinkedHashSet<>();
                                for (KnowledgeFigure f : reuseList) {
                                    var chunks = chunksByDoc.computeIfAbsent(String.valueOf(f.getChunkDocumentId()),
                                            k -> pipeline.chunkTexts(f.getChunkDocumentId()));
                                    queue.applyResult(f.getId(), chunks);
                                    docs.add(f.getDocumentId());
                                }
                                docs.forEach(queue::relinkDocument);
                            });
                        }
                        for (KnowledgeDocument d : toExtract) {
                            pipeline.submit(kbId, d.getId());
                        }
                    }
                });
        out.put("queued", queueIds.size());
        return out;
    }

    // ==================== M4 以图检索 ====================

    /** 补算图片向量：confirm=false 只估算张数，true 开始后台补算 */
    public Map<String, Object> buildVectors(String kbId, boolean confirm, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        if (vectors == null) {
            throw new IllegalStateException("以图检索不可用");
        }
        if (!FigureVectorService.switchedOn(kb)) {
            throw new IllegalArgumentException("先在图文设置里打开「以图检索」");
        }
        FigureVectorService.ModelState m = vectors.model(kb);
        if (!m.available()) {
            throw new IllegalArgumentException(m.reason());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pending", vectors.pendingCount(kb));
        out.put("model", m.config().getName() + " / " + m.config().getModelName());
        out.put("cloud", m.cloud());
        if (confirm) {
            out.put("started", vectors.buildAsync(kbId));
        }
        out.put("progress", vectors.progress(kbId));
        return out;
    }

    /**
     * 以图检索试一试：用一句话或一张图找最像的图，列出相似度（不看门槛，方便调门槛）。
     * 和回答时一样只返回启用的、文档启用的图。
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> vectorSearch(String kbId, String query, byte[] image, CurrentActor actor) {
        return vectorSearch(kbId, query, image, 8, actor);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> vectorSearch(String kbId, String query, byte[] image, int max, CurrentActor actor) {
        max = Math.max(1, Math.min(20, max));
        KnowledgeBase kb = requireView(kbId, actor);
        if (vectors == null || !FigureVectorService.switchedOn(kb)) {
            throw new IllegalArgumentException("先在图文设置里打开「以图检索」");
        }
        FigureVectorService.ModelState m = vectors.model(kb);
        if (!m.available()) {
            throw new IllegalArgumentException(m.reason());
        }
        List<FigureVectorService.Hit> hits = image != null && image.length > 0
                ? vectors.searchImage(List.of(kbId), image, max, -1.0)
                : vectors.topText(kbId, query, max);
        double threshold = FigureVectorService.threshold(kb);
        Map<String, ChatAttachment> byId = new HashMap<>();
        for (ChatAttachment a : attachmentsForIds(hits.stream().map(FigureVectorService.Hit::figureId).toList(),
                FIGURE_VECTOR, Set.of(), max)) {
            byId.put(a.figureId(), a);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (FigureVectorService.Hit h : hits) {
            ChatAttachment a = byId.get(h.figureId());
            if (a == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("figure", a);
            row.put("score", h.score());
            row.put("passed", h.score() >= threshold);
            out.add(row);
        }
        return out;
    }

    public static final String FIGURE_VECTOR = "IMAGE_VECTOR";

    /**
     * 按图片 ID 做回答附件（以图检索找到的图）：跳过停用的图、停用的文档、纯文字库，exclude 里的和同一文件已带过的不再带。
     */
    @Transactional(readOnly = true)
    public List<ChatAttachment> attachmentsForIds(List<String> figureIds, String relation, Set<String> exclude, int max) {
        if (figureIds == null || figureIds.isEmpty() || max <= 0) {
            return List.of();
        }
        Map<String, KnowledgeFigure> byId = new HashMap<>();
        for (KnowledgeFigure f : figureRepository.findByIdIn(new LinkedHashSet<>(figureIds))) {
            byId.put(f.getId(), f);
        }
        Set<String> skipFiles = new HashSet<>();
        if (exclude != null && !exclude.isEmpty()) {
            for (KnowledgeFigure f : figureRepository.findByIdIn(new LinkedHashSet<>(exclude))) {
                if (f.getSha256() != null) {
                    skipFiles.add(f.getDocumentId() + "|" + f.getSha256());
                }
            }
        }
        Map<String, Optional<KnowledgeBase>> kbs = new HashMap<>();
        Map<String, Optional<KnowledgeDocument>> docs = new HashMap<>();
        List<ChatAttachment> out = new ArrayList<>();
        for (String id : new LinkedHashSet<>(figureIds)) {
            if (out.size() >= max || exclude != null && exclude.contains(id)) {
                continue;
            }
            KnowledgeFigure f = byId.get(id);
            if (f == null || Boolean.FALSE.equals(f.getEnabled())) {
                continue;
            }
            if (f.getSha256() != null && !skipFiles.add(f.getDocumentId() + "|" + f.getSha256())) {
                continue;
            }
            KnowledgeBase kb = kbs.computeIfAbsent(f.getKnowledgeBaseId(), kbRepository::findById).orElse(null);
            KnowledgeDocument doc = docs.computeIfAbsent(f.getDocumentId(), documentRepository::findById).orElse(null);
            if (kb == null || !kb.textImageMode() || doc == null || Boolean.FALSE.equals(doc.getEnabled())) {
                continue;
            }
            out.add(attachment(f, doc, relation));
        }
        return out;
    }

    /** 召回测试里的一条命中：chunkId、父块 ID，图片切片还带 figureId；score 为检索分（整次选图时用） */
    public record ChunkRef(String chunkId, String parentChunkId, String figureId, Double score) {
        public ChunkRef(String chunkId, String parentChunkId, String figureId) {
            this(chunkId, parentChunkId, figureId, null);
        }
    }

    /**
     * 召回测试：按整次回答的规则（同一批命中、同样的排名和分数、同一个问题）算最终会带哪几张图、其余为什么没带。
     * 和逐条预览分开：逐条预览只看单个分块关联了哪些图。
     */
    @Transactional(readOnly = true)
    public FigureSelection finalSelection(String kbId, List<ChunkRef> refs, String query, CurrentActor actor) {
        KnowledgeBase kb = requireView(kbId, actor);
        if (!kb.textImageMode() || refs == null || refs.isEmpty()) {
            return new FigureSelection(List.of(), Map.of("result", "NO_CHUNKS"));
        }
        List<RetrievedChunk> chunks = new ArrayList<>();
        for (ChunkRef r : refs.stream().limit(50).toList()) {
            if (r == null || r.chunkId() == null) {
                continue;
            }
            Map<String, Object> meta = new HashMap<>();
            if (r.figureId() != null && !r.figureId().isBlank()) {
                meta.put("figureId", r.figureId());
            }
            chunks.add(RetrievedChunk.builder().chunkId(r.chunkId()).parentChunkId(r.parentChunkId())
                    .content("").score(r.score()).metadata(meta).build());
        }
        FigureSelection sel = selectFigures(chunks, null, MAX_ANSWER_FIGURES, query == null ? "" : query);
        List<ChatAttachment> own = sel.attachments().stream().filter(a -> kbId.equals(a.knowledgeBaseId())).toList();
        return new FigureSelection(own, sel.report());
    }

    /** 召回测试：每条命中分块各自会带出哪些图（和回答选图的规则一样，每条最多 3 张）。chunkId → 图片 */
    @Transactional(readOnly = true)
    public Map<String, List<ChatAttachment>> figuresForChunks(String kbId, List<ChunkRef> refs, CurrentActor actor) {
        return figuresForChunks(kbId, refs, null, actor);
    }

    /** @param query 召回测试的问题：和回答时一样，只显示和问题相关的图 */
    @Transactional(readOnly = true)
    public Map<String, List<ChatAttachment>> figuresForChunks(String kbId, List<ChunkRef> refs, String query, CurrentActor actor) {
        KnowledgeBase kb = requireView(kbId, actor);
        Map<String, List<ChatAttachment>> out = new LinkedHashMap<>();
        if (!kb.textImageMode() || refs == null) {
            return out;
        }
        for (ChunkRef r : refs.stream().limit(50).toList()) {
            if (r == null || r.chunkId() == null) {
                continue;
            }
            Map<String, Object> meta = new HashMap<>();
            if (r.figureId() != null && !r.figureId().isBlank()) {
                meta.put("figureId", r.figureId());
            }
            RetrievedChunk c = RetrievedChunk.builder().chunkId(r.chunkId()).parentChunkId(r.parentChunkId())
                    .content("").metadata(meta).build();
            List<ChatAttachment> list = attachmentsFor(List.of(c), null, MAX_ANSWER_FIGURES, query).stream()
                    .filter(a -> kbId.equals(a.knowledgeBaseId())).toList();
            if (!list.isEmpty()) {
                out.put(r.chunkId(), list);
            }
        }
        return out;
    }

    /** 删除知识库：图片记录和关联在本事务里删，文件在提交后删 */
    @Transactional
    public void deleteByKnowledgeBase(String kbId) {
        if (vectors != null) {
            try {
                vectors.clear(kbId);
            } catch (RuntimeException e) {
                log.warn("清理图片向量失败 kb={}: {}", kbId, e.getMessage());
            }
        }
        List<KnowledgeFigure> figures = figureRepository.findByKnowledgeBaseId(kbId);
        if (figures.isEmpty()) {
            return;
        }
        List<String> ids = figures.stream().map(KnowledgeFigure::getId).toList();
        linkRepository.deleteByFigureIdIn(ids);
        figureRepository.deleteAllById(ids);
        Runnable files = () -> figures.forEach(pipeline::deleteFiles);
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            pipeline.runAsync(files);
                        }
                    });
        } else {
            pipeline.runAsync(files);
        }
    }

    // ==================== 回答配图 ====================

    private static int relationRank(String type) {
        return KnowledgeChunkFigure.CAPTION.equals(type) || KnowledgeChunkFigure.MANUAL.equals(type) ? 0
                : KnowledgeChunkFigure.VLM_REVIEW.equals(type) ? 1 : 2;
    }

    /**
     * 从最终交给模型的切片里取关联图片：按切片排名、关联类型（图注 / 手动优先）选图，同一张图只出现一次。
     * 只返回启用的、所属知识库是图文模式的图。
     *
     * @param merged 去重时被并掉的切片：保留的切片 ID → 被并掉的切片 ID（同一文档在两个知识库里）
     */
    @Transactional(readOnly = true)
    public List<ChatAttachment> attachmentsFor(List<RetrievedChunk> chunks, Map<String, List<String>> merged, int max) {
        return attachmentsFor(chunks, merged, max, null);
    }

    /** 只从排名前几、分数接近第一名的切片里取图（排在后面的切片多半和问题关系不大） */
    static final int FIGURE_TOP_CHUNKS = 3;
    static final double FIGURE_SCORE_RATIO = 0.7;

    /** 问题里这些词太泛，不用来判断图和问题是否相关 */
    private static final Set<String> GENERIC_QUERY_WORDS = Set.of("如何", "怎么", "怎样", "什么", "哪里", "哪儿", "哪个",
            "可以", "能否", "是否", "请问", "一下", "进行", "我们", "你们", "这个", "那个", "需要", "为什么", "多少");

    static Set<String> queryTokens(String query) {
        if (query == null || query.isBlank()) {
            return Set.of();
        }
        Set<String> out = new HashSet<>(FigureMatcher.clean(com.shimeta.rag.pipeline.ChineseTokenizer.tokenize(query)));
        out.removeAll(GENERIC_QUERY_WORDS);
        return out;
    }

    /** 图和问题至少有一个实词相同（看图注、章节、图中文字和描述）；问题里没有实词时不判断 */
    static boolean relevantToQuery(KnowledgeFigure f, Set<String> queryTokens) {
        return relevantToQuery(f, queryTokens, Set.of());
    }

    /**
     * 判断相关时不看界面框架词：截图左侧导航栏里的「授权管理」不能让「设备预警」截图和「如何授权服务器」算相关。
     * 这里的界面词比关联时更宽（同一文档 15% 以上的截图都有），只用来过滤回答配图，不影响关联。
     */
    static final double RELEVANCE_CHROME_RATIO = 0.15;

    static boolean relevantToQuery(KnowledgeFigure f, Set<String> queryTokens, Set<String> chrome) {
        if (queryTokens.isEmpty()) {
            return true;
        }
        String text = String.join(" ", java.util.Objects.toString(f.getCaption(), ""), java.util.Objects.toString(f.getSectionTitle(), ""),
                java.util.Objects.toString(f.getRecognizedText(), ""), java.util.Objects.toString(f.getDescription(), ""));
        if (text.isBlank()) {
            return false;
        }
        Set<String> figureTokens = new HashSet<>(FigureMatcher.clean(com.shimeta.rag.pipeline.ChineseTokenizer.tokenize(text)));
        // 图注、章节里的词是人写的，不算界面词
        Set<String> trusted = new HashSet<>(FigureMatcher.clean(com.shimeta.rag.pipeline.ChineseTokenizer.tokenize(
                java.util.Objects.toString(f.getCaption(), "") + " " + java.util.Objects.toString(f.getSectionTitle(), ""))));
        figureTokens.removeIf(t -> chrome.contains(t) && !trusted.contains(t));
        return queryTokens.stream().anyMatch(figureTokens::contains);
    }

    /**
     * 选图结果和说明：attachments 是最终带上的图；report 说明为什么带了这几张、其余的为什么没带，
     * 写进调用链（「没有关联」「没检索到」「被选图规则过滤」分开）。
     * report：chunks（参与选图的切片数）、droppedChunks（排名靠后或分数不到第一名 70% 的切片数）、
     * linkedChunks（有关联图的切片数）、picked、skipped（[{figureId, reason}]）、result（为空时的原因）。
     */
    public record FigureSelection(List<ChatAttachment> attachments, Map<String, Object> report) {
    }

    /**
     * @param query 用户问题；不为空时只带和问题有相同实词的图，并且只看排名靠前的切片
     */
    @Transactional(readOnly = true)
    public List<ChatAttachment> attachmentsFor(List<RetrievedChunk> chunks, Map<String, List<String>> merged, int max,
                                               String query) {
        return selectFigures(chunks, merged, max, query).attachments();
    }

    private static FigureSelection emptySelection(Map<String, Object> report, String result) {
        report.put("picked", List.of());
        report.put("result", result);
        return new FigureSelection(List.of(), report);
    }

    /**
     * 选图：
     * <ol>
     *   <li>只看排名前 3、分数不低于第一名 70% 的正文切片（图片识别切片只看分数）；</li>
     *   <li>候选顺序：切片排名 → 关联类型（图注 / 手动优先）→ 匹配分；同一父块的其他子切片关联的图排在所有直接关联之后，
     *       而且必须和问题有相同实词才带（不能只凭同属一个父块就带图）；</li>
     *   <li>同一张图（同一文件）在文档里出现多处时只带排名最靠前的那一处，返回那一处的页码和章节；</li>
     *   <li>过滤停用的图、纯文字库、停用的文档、和问题没有相同实词的图，最多 max 张。</li>
     * </ol>
     */
    @Transactional(readOnly = true)
    public FigureSelection selectFigures(List<RetrievedChunk> chunks, Map<String, List<String>> merged, int max, String query) {
        Map<String, Object> report = new LinkedHashMap<>();
        if (chunks == null || chunks.isEmpty() || max <= 0) {
            report.put("chunks", 0);
            return emptySelection(report, "NO_CHUNKS");
        }
        int dropped = 0;
        if (query != null) {
            double top = chunks.stream().filter(c -> c.score() != null).mapToDouble(RetrievedChunk::score).max().orElse(0);
            List<RetrievedChunk> kept = new ArrayList<>();
            int textRank = 0;
            for (RetrievedChunk c : chunks) {
                boolean figureChunk = c.metadata() != null && c.metadata().get("figureId") != null;
                boolean closeToTop = top <= 0 || c.score() == null || c.score() >= top * FIGURE_SCORE_RATIO;
                if (figureChunk ? closeToTop : textRank++ < FIGURE_TOP_CHUNKS && closeToTop) {
                    kept.add(c);
                } else {
                    dropped++;
                }
            }
            chunks = kept;
        }
        report.put("chunks", chunks.size());
        report.put("droppedChunks", dropped);
        if (chunks.isEmpty()) {
            return emptySelection(report, "NO_CHUNKS");
        }
        Set<String> qTokens = queryTokens(query);
        // 每个切片（按排名）对应的候选图：派生切片直接带图，普通切片查关联表；同一父块的其他子切片单独列
        List<List<String>> chunkIdGroups = new ArrayList<>();
        List<List<String>> siblingGroups = new ArrayList<>();
        Set<String> parentIds = new LinkedHashSet<>();
        for (RetrievedChunk c : chunks) {
            List<String> group = new ArrayList<>();
            if (c.chunkId() != null) {
                group.add(c.chunkId());
            }
            if (merged != null && c.chunkId() != null) {
                group.addAll(merged.getOrDefault(c.chunkId(), List.of()));
            }
            chunkIdGroups.add(group);
            if (c.parentChunkId() != null) {
                parentIds.add(c.parentChunkId());
            }
        }
        Map<String, List<String>> siblings = new HashMap<>();
        if (!parentIds.isEmpty()) {
            for (var row : chunkRepository.findIdsByParentChunkIdIn(parentIds)) {
                siblings.computeIfAbsent(row.getParentChunkId(), k -> new ArrayList<>()).add(row.getId());
            }
        }
        Set<String> allChunkIds = new LinkedHashSet<>();
        for (int i = 0; i < chunks.size(); i++) {
            RetrievedChunk c = chunks.get(i);
            List<String> group = chunkIdGroups.get(i);
            List<String> sib = new ArrayList<>();
            if (c.parentChunkId() != null) {
                for (String id : siblings.getOrDefault(c.parentChunkId(), List.of())) {
                    if (!group.contains(id)) {
                        sib.add(id);
                    }
                }
            }
            siblingGroups.add(sib);
            allChunkIds.addAll(group);
            allChunkIds.addAll(sib);
        }
        Map<String, List<KnowledgeChunkFigure>> linksByChunk = new HashMap<>();
        if (!allChunkIds.isEmpty()) {
            for (KnowledgeChunkFigure l : linkRepository.findByChunkIdIn(allChunkIds)) {
                linksByChunk.computeIfAbsent(l.getChunkId(), k -> new ArrayList<>()).add(l);
            }
        }
        Comparator<KnowledgeChunkFigure> byRelation = Comparator.comparingInt((KnowledgeChunkFigure l) -> relationRank(l.getRelationType()))
                .thenComparing(l -> -(l.getMatchScore() == null ? 0 : l.getMatchScore()));
        // 候选：{图片 ID, 关联类型, 是否只因同一父块}
        List<String[]> ordered = new ArrayList<>();
        int linkedChunks = 0;
        for (int i = 0; i < chunks.size(); i++) {
            RetrievedChunk c = chunks.get(i);
            Object figureId = c.metadata() == null ? null : c.metadata().get("figureId");
            boolean any = false;
            if (figureId != null) {
                ordered.add(new String[]{String.valueOf(figureId), "FIGURE_TEXT", "0"});
                any = true;
            }
            List<KnowledgeChunkFigure> links = new ArrayList<>();
            for (String id : chunkIdGroups.get(i)) {
                links.addAll(linksByChunk.getOrDefault(id, List.of()));
            }
            links.sort(byRelation);
            for (KnowledgeChunkFigure l : links) {
                ordered.add(new String[]{l.getFigureId(), l.getRelationType(), "0"});
                any = true;
            }
            if (any) {
                linkedChunks++;
            }
        }
        for (int i = 0; i < chunks.size(); i++) {
            List<KnowledgeChunkFigure> links = new ArrayList<>();
            for (String id : siblingGroups.get(i)) {
                links.addAll(linksByChunk.getOrDefault(id, List.of()));
            }
            links.sort(byRelation);
            for (KnowledgeChunkFigure l : links) {
                ordered.add(new String[]{l.getFigureId(), l.getRelationType(), "1"});
            }
        }
        report.put("linkedChunks", linkedChunks);
        if (ordered.isEmpty()) {
            return emptySelection(report, "NO_LINKS");
        }
        Set<String> figureIds = new LinkedHashSet<>();
        for (String[] o : ordered) {
            figureIds.add(o[0]);
        }
        Map<String, KnowledgeFigure> figures = new HashMap<>();
        for (KnowledgeFigure f : figureRepository.findByIdIn(figureIds)) {
            figures.put(f.getId(), f);
        }
        Map<String, Optional<KnowledgeBase>> kbs = new HashMap<>();
        Map<String, Optional<KnowledgeDocument>> docs = new HashMap<>();
        List<ChatAttachment> out = new ArrayList<>();
        Set<String> used = new HashSet<>();
        Set<String> usedFiles = new HashSet<>();
        Map<String, String> skipped = new LinkedHashMap<>();
        Map<String, Set<String>> chromeByDoc = new HashMap<>();
        for (String[] o : ordered) {
            if (!used.add(o[0])) {
                continue;
            }
            KnowledgeFigure f = figures.get(o[0]);
            if (f == null) {
                continue;
            }
            if (out.size() >= max) {
                skipped.putIfAbsent(f.getId(), "LIMIT");
                continue;
            }
            if (Boolean.FALSE.equals(f.getEnabled())) {
                skipped.put(f.getId(), "DISABLED");
                continue;
            }
            boolean siblingOnly = "1".equals(o[2]);
            if (siblingOnly && qTokens.isEmpty()) {
                skipped.put(f.getId(), "SIBLING_ONLY");
                continue;
            }
            // 人工关联、图注关联到命中段落的图是确定的，不再要求图里的字和问题有相同的词
            // （截图里的字常常和问题对不上，例如「节目编辑器」的截图里只有天气元素的文字）
            boolean confirmed = !siblingOnly && (KnowledgeChunkFigure.MANUAL.equals(o[1]) || KnowledgeChunkFigure.CAPTION.equals(o[1]));
            if (!confirmed && !relevantToQuery(f, qTokens, qTokens.isEmpty() ? Set.of() : chromeByDoc.computeIfAbsent(f.getDocumentId(), this::relevanceChrome))) {
                skipped.put(f.getId(), siblingOnly ? "SIBLING_ONLY" : "NOT_RELEVANT");
                continue;
            }
            if (f.getSha256() != null && !usedFiles.add(f.getDocumentId() + "|" + f.getSha256())) {
                skipped.put(f.getId(), "SAME_IMAGE");
                continue;
            }
            KnowledgeBase kb = kbs.computeIfAbsent(f.getKnowledgeBaseId(), kbRepository::findById).orElse(null);
            KnowledgeDocument doc = docs.computeIfAbsent(f.getDocumentId(), documentRepository::findById).orElse(null);
            if (kb == null || !kb.textImageMode()) {
                skipped.put(f.getId(), "TEXT_ONLY_KB");
                continue;
            }
            if (doc == null || Boolean.FALSE.equals(doc.getEnabled())) {
                skipped.put(f.getId(), "DOC_DISABLED");
                continue;
            }
            String relation = "FIGURE_TEXT".equals(o[1]) ? (f.getRecognizer() == null ? "VLM" : f.getRecognizer()) : o[1];
            out.add(attachment(f, doc, relation));
        }
        report.put("picked", out.stream().map(ChatAttachment::figureId).toList());
        if (!skipped.isEmpty()) {
            List<Map<String, Object>> list = new ArrayList<>();
            skipped.forEach((id, reason) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("figureId", id);
                m.put("reason", reason);
                list.add(m);
            });
            report.put("skipped", list);
        }
        if (out.isEmpty()) {
            report.put("result", "ALL_FILTERED");
        }
        return new FigureSelection(out, report);
    }

    /** 界面词缓存：文档 ID → (图片指纹, 界面词)。指纹变了才重算，不用每次回答都把所有图的文字分一遍词 */
    private record ChromeEntry(String fingerprint, Set<String> tokens) {
    }

    private final Map<String, ChromeEntry> chromeCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int CHROME_CACHE_MAX = 500;

    /** 文档截图里反复出现的界面词（只用于判断回答配图是否和问题相关） */
    Set<String> relevanceChrome(String documentId) {
        String fp = fingerprint(documentId);
        ChromeEntry cached = chromeCache.get(documentId);
        if (cached != null && cached.fingerprint().equals(fp)) {
            return cached.tokens();
        }
        Set<String> tokens = FigureMatcher.chromeTokens(figureRepository.findByDocumentIdOrderByFigureNoAsc(documentId).stream()
                .filter(x -> KnowledgeFigure.REC_TEXT.equals(x.getRecognitionStatus()))
                .map(KnowledgeFigure::getRecognizedText).toList(), RELEVANCE_CHROME_RATIO, 4);
        if (chromeCache.size() >= CHROME_CACHE_MAX) {
            chromeCache.clear();
        }
        chromeCache.put(documentId, new ChromeEntry(fp, Set.copyOf(tokens)));
        return tokens;
    }

    private String fingerprint(String documentId) {
        List<Object[]> rows = figureRepository.fingerprintByDocument(documentId);
        if (rows == null || rows.isEmpty() || rows.get(0) == null) {
            return "0";
        }
        Object[] r = rows.get(0);
        return r[0] + "|" + r[1];
    }

    /** 开放接口 / 分享链接 / IM 调用时，图片地址绑定本次调用的凭证 */
    private static String currentKeyId() {
        var ctx = com.shimeta.security.OpenApiContext.get();
        return ctx == null || ctx.getKey() == null ? null : ctx.getKey().getId();
    }

    private ChatAttachment attachment(KnowledgeFigure f, KnowledgeDocument doc, String relation) {
        return attachment(f, doc, relation, currentKeyId());
    }

    private ChatAttachment attachment(KnowledgeFigure f, KnowledgeDocument doc, String relation, String keyId) {
        return new ChatAttachment(ChatAttachment.KNOWLEDGE_FIGURE, f.getId(), f.getKnowledgeBaseId(), f.getDocumentId(),
                doc == null ? null : doc.getName(), f.getPageIndex() == null ? null : f.getPageIndex() + 1,
                f.getSectionTitle(), f.getCaption(), relation, signer.contentUrl(f.getId(), keyId),
                f.getThumbnailKey() == null ? signer.contentUrl(f.getId(), keyId) : signer.thumbnailUrl(f.getId(), keyId),
                f.getWidth(), f.getHeight());
    }

    /** 历史会话重新打开：按图片 ID 重新签名（重新校验查看权限；已删除或无权访问的不返回） */
    @Transactional(readOnly = true)
    public List<ChatAttachment> sign(List<String> figureIds, CurrentActor actor) {
        if (figureIds == null || figureIds.isEmpty() || actor == null) {
            return List.of();
        }
        List<ChatAttachment> out = new ArrayList<>();
        Map<String, Boolean> allowed = new HashMap<>();
        Map<String, KnowledgeFigure> byId = new HashMap<>();
        for (KnowledgeFigure f : figureRepository.findByIdIn(new LinkedHashSet<>(figureIds))) {
            byId.put(f.getId(), f);
        }
        for (String id : new LinkedHashSet<>(figureIds)) {
            KnowledgeFigure f = byId.get(id);
            if (f == null || Boolean.FALSE.equals(f.getEnabled())) {
                continue;
            }
            boolean ok = allowed.computeIfAbsent(f.getKnowledgeBaseId(), kbId -> kbRepository.findById(kbId)
                    .map(kb -> kb.textImageMode() && authorization.canViewKnowledgeBase(actor, kb)).orElse(false));
            if (ok) {
                out.add(attachment(f, documentRepository.findById(f.getDocumentId()).orElse(null), null));
            }
        }
        return out;
    }

    /** 分享链接 / 开放接口的历史会话：只签智能体当前关联的知识库里的图 */
    @Transactional(readOnly = true)
    public List<ChatAttachment> signForKnowledgeBases(List<String> figureIds, java.util.Collection<String> knowledgeBaseIds,
                                                      String keyId) {
        if (figureIds == null || figureIds.isEmpty() || knowledgeBaseIds == null || knowledgeBaseIds.isEmpty()) {
            return List.of();
        }
        Set<String> allowedKbs = new HashSet<>(knowledgeBaseIds);
        List<ChatAttachment> out = new ArrayList<>();
        for (KnowledgeFigure f : figureRepository.findByIdIn(new LinkedHashSet<>(figureIds))) {
            if (Boolean.FALSE.equals(f.getEnabled()) || !allowedKbs.contains(f.getKnowledgeBaseId())) {
                continue;
            }
            boolean image = kbRepository.findById(f.getKnowledgeBaseId()).map(KnowledgeBase::textImageMode).orElse(false);
            if (image) {
                out.add(attachment(f, documentRepository.findById(f.getDocumentId()).orElse(null), null, keyId));
            }
        }
        return out;
    }

    // ==================== 图片读取 ====================

    public record FigureContent(byte[] bytes, String mimeType) {
    }

    /** 签名有效、图片启用、知识库仍是图文模式才返回 */
    @Transactional(readOnly = true)
    public Optional<FigureContent> content(String figureId, boolean thumbnail, Long exp, String keyId, String sig) {
        if (!signer.verify(figureId, exp, keyId, sig) || keyId != null && !keyId.isBlank() && !keyUsable(keyId)) {
            return Optional.empty();
        }
        KnowledgeFigure f = figureRepository.findById(figureId).orElse(null);
        if (f == null || Boolean.FALSE.equals(f.getEnabled())) {
            return Optional.empty();
        }
        KnowledgeBase kb = kbRepository.findById(f.getKnowledgeBaseId()).orElse(null);
        if (kb == null || !kb.textImageMode()) {
            return Optional.empty();
        }
        String key = thumbnail && f.getThumbnailKey() != null ? f.getThumbnailKey() : f.getObjectKey();
        String mime = thumbnail && f.getThumbnailKey() != null ? "image/jpeg" : f.getMimeType();
        try (InputStream in = storage.getObject(key)) {
            return Optional.of(new FigureContent(in.readAllBytes(), mime == null ? "image/jpeg" : mime));
        } catch (Exception e) {
            log.debug("读取图片失败 {}: {}", key, e.getMessage());
            return Optional.empty();
        }
    }

    /** 凭证还能用：没吊销、没过期；分享链接的凭证还要链接是启用状态（停用、重置、删除后图片立即打不开） */
    boolean keyUsable(String keyId) {
        if (keyRepository == null) {
            return true;
        }
        var key = keyRepository.findById(keyId).orElse(null);
        if (key == null) {
            return false;
        }
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        boolean active = "ACTIVE".equalsIgnoreCase(key.getStatus()) && key.getRevokedAt() == null
                || key.getGraceExpiresAt() != null && key.getGraceExpiresAt().isAfter(now);
        if (!active || key.getExpiresAt() != null && key.getExpiresAt().isBefore(now)) {
            return false;
        }
        if (shareLinkRepository != null && com.shimeta.service.OpenApiKeyService.MANAGED_BY_SHARE_LINK.equals(key.getManagedBy())) {
            return shareLinkRepository.findFirstByApiKeyId(keyId)
                    .map(l -> com.shimeta.model.AgentShareLink.STATUS_ACTIVE.equals(l.getStatus())).orElse(false);
        }
        return true;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
