package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.rag.SpringAiKnowledgeBaseProvider;
import com.shimeta.rag.dto.KnowledgeCostStatsDto;
import com.shimeta.rag.pipeline.ChunkSettings;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.figure.KnowledgeFigureService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 平台自研（SPRING_AI）知识库文档异步建索引与实时百分比进度追踪服务。
 * 上传接口落盘原件并创建 waiting 文档后立即返回，本服务在后台执行「解析 / OCR → 切片 → 逐块向量化 → 落库」，
 * 并通过内存快照向前端提供实时阶段与百分比（0–100%）。
 */
@Service
public class DocumentIndexingService {

    private static final Logger log = LoggerFactory.getLogger(DocumentIndexingService.class);
    private static final long TERMINAL_RETENTION_MS = 10 * 60 * 1000L;
    private static final int MAX_ERROR_LEN = 1000;

    public static final String STAGE_QUEUED = "QUEUED";
    public static final String STAGE_PARSING = "PARSING";
    public static final String STAGE_OCR = "OCR";
    public static final String STAGE_CHUNKING = "CHUNKING";
    public static final String STAGE_EMBEDDING = "EMBEDDING";
    public static final String STAGE_SAVING = "SAVING";
    public static final String STAGE_COMPLETED = "COMPLETED";
    public static final String STAGE_FAILED = "FAILED";

    public record IndexingJob(
            String documentId,
            String knowledgeBaseId,
            String externalDatasetId,
            String externalDocId,
            String fileName,
            byte[] fileBytes,
            ChunkSettings chunkSettings,
            boolean textImageMode,
            boolean autoExtractQa,
            CurrentActor actor
    ) {
        public boolean pdfOcr() {
            return chunkSettings != null && chunkSettings.pdfOcr();
        }
    }

    public record ProgressSnapshot(
            String documentId,
            String knowledgeBaseId,
            String documentName,
            String stage,
            String stageLabel,
            int percent,
            int done,
            int total,
            boolean pdfOcr,
            String error,
            long updatedAt
    ) {
        public boolean terminal() {
            return STAGE_COMPLETED.equals(stage) || STAGE_FAILED.equals(stage);
        }
    }

    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final KnowledgeDocumentRepository documentRepository;
    private final SpringAiKnowledgeBaseProvider springAiProvider;

    private ApplicationEventPublisher eventPublisher;
    private QaExtractionService qaExtractionService;

    private final ConcurrentHashMap<String, ProgressSnapshot> progressMap = new ConcurrentHashMap<>();
    private final Set<String> cancelledDocIds = ConcurrentHashMap.newKeySet();

    private Executor executor;

    public DocumentIndexingService(KnowledgeBaseRepository knowledgeBaseRepository,
                                   KnowledgeDocumentRepository documentRepository,
                                   SpringAiKnowledgeBaseProvider springAiProvider) {
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.documentRepository = documentRepository;
        this.springAiProvider = springAiProvider;
        AtomicInteger seq = new AtomicInteger(1);
        this.executor = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "doc-index-worker-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    @Autowired(required = false)
    public void setEventPublisher(ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    @Autowired(required = false)
    public void setQaExtractionService(@Lazy QaExtractionService qaExtractionService) {
        this.qaExtractionService = qaExtractionService;
    }

    /** 仅供单元测试注入同步执行器 */
    void setExecutor(Executor executor) {
        if (this.executor instanceof ExecutorService es) {
            es.shutdownNow();
        }
        this.executor = executor;
    }

    @PreDestroy
    public void shutdown() {
        if (this.executor instanceof ExecutorService es) {
            es.shutdownNow();
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void failInterruptedDocuments() {
        try {
            List<KnowledgeDocument> stuck = documentRepository.findByIndexingStatusIn(List.of("waiting", "indexing"));
            if (stuck.isEmpty()) {
                return;
            }
            Map<String, String> kbProviders = new HashMap<>();
            int fixed = 0;
            for (KnowledgeDocument doc : stuck) {
                String provider = kbProviders.computeIfAbsent(doc.getKnowledgeBaseId(), id ->
                        knowledgeBaseRepository.findById(id).map(KnowledgeBase::getProvider).orElse(""));
                if ("SPRING_AI".equalsIgnoreCase(provider)) {
                    doc.setIndexingStatus("error");
                    doc.setErrorMessage("服务重启，文档索引任务中断，请删除后重新上传");
                    documentRepository.save(doc);
                    fixed++;
                }
            }
            if (fixed > 0) {
                log.info("文档异步索引启动恢复：已将 {} 个中断的自研知识库文档标记为异常", fixed);
            }
        } catch (Exception e) {
            log.warn("文档异步索引启动恢复失败: {}", e.getMessage());
        }
    }

    /** 记录初始排队快照（可在事务提交前调用，让上传接口返回值立刻带上 0% 进度） */
    public ProgressSnapshot registerQueued(IndexingJob job) {
        cancelledDocIds.remove(job.documentId());
        ProgressSnapshot snapshot = buildQueuedSnapshot(job);
        progressMap.put(job.documentId(), snapshot);
        return snapshot;
    }

    /** 提交后台异步索引任务 */
    public void submit(IndexingJob job) {
        cancelledDocIds.remove(job.documentId());
        progressMap.putIfAbsent(job.documentId(), buildQueuedSnapshot(job));
        executor.execute(() -> process(job));
    }

    private static ProgressSnapshot buildQueuedSnapshot(IndexingJob job) {
        return new ProgressSnapshot(
                job.documentId(),
                job.knowledgeBaseId(),
                job.fileName(),
                STAGE_QUEUED,
                stageLabel(STAGE_QUEUED),
                0,
                0,
                0,
                job.pdfOcr(),
                null,
                System.currentTimeMillis()
        );
    }

    /** 取消正在排队或处理中的文档索引（如用户删除文档） */
    public void cancelAndClear(String documentId) {
        if (documentId == null || documentId.isBlank()) {
            return;
        }
        cancelledDocIds.add(documentId);
        progressMap.remove(documentId);
    }

    /** 取消某个知识库下的全部异步建索引任务（如删除整个知识库） */
    public void cancelAndClearByKnowledgeBase(String knowledgeBaseId) {
        if (knowledgeBaseId == null || knowledgeBaseId.isBlank()) {
            return;
        }
        progressMap.forEach((docId, snap) -> {
            if (knowledgeBaseId.equals(snap.knowledgeBaseId())) {
                cancelledDocIds.add(docId);
                progressMap.remove(docId);
            }
        });
    }

    /** 给文档列表填充当前内存中的实时进度（仅对 waiting / indexing 状态的文档生效） */
    public void fillProgress(List<KnowledgeDocument> docs) {
        if (docs == null || docs.isEmpty()) {
            return;
        }
        evictStaleSnapshots();
        for (KnowledgeDocument doc : docs) {
            if (doc == null || doc.getId() == null) {
                continue;
            }
            String status = doc.getIndexingStatus();
            if (!"waiting".equalsIgnoreCase(status) && !"indexing".equalsIgnoreCase(status)) {
                continue;
            }
            ProgressSnapshot snap = progressMap.get(doc.getId());
            if (snap != null) {
                doc.setIndexingPercent(snap.percent());
                doc.setIndexingStage(snap.stage());
                doc.setIndexingStageLabel(snap.stageLabel());
                doc.setIndexingDone(snap.done());
                doc.setIndexingTotal(snap.total());
            }
        }
    }

    /** 查询指定知识库当前及最近 10 分钟内的文档建索引进度列表 */
    public List<ProgressSnapshot> listProgress(String knowledgeBaseId) {
        evictStaleSnapshots();
        if (knowledgeBaseId == null || knowledgeBaseId.isBlank()) {
            return List.of();
        }
        return progressMap.values().stream()
                .filter(s -> knowledgeBaseId.equals(s.knowledgeBaseId()))
                .sorted(Comparator.comparing(ProgressSnapshot::terminal)
                        .thenComparing(Comparator.comparingLong(ProgressSnapshot::updatedAt).reversed()))
                .toList();
    }

    public Optional<ProgressSnapshot> getProgress(String documentId) {
        evictStaleSnapshots();
        return Optional.ofNullable(progressMap.get(documentId));
    }

    void process(IndexingJob job) {
        String docId = job.documentId();
        boolean pdfOcr = job.pdfOcr();
        if (isCancelled(docId)) {
            cleanupCancelled(job, false);
            return;
        }

        Optional<KnowledgeDocument> docOpt = documentRepository.findById(docId);
        if (docOpt.isEmpty()) {
            cleanupCancelled(job, false);
            return;
        }

        try {
            KnowledgeDocument doc = docOpt.get();
            doc.setIndexingStatus("indexing");
            doc.setErrorMessage(null);
            documentRepository.save(doc);

            SpringAiKnowledgeBaseProvider.IndexProgressListener listener = (stage, done, total) -> {
                if (isCancelled(docId)) {
                    return;
                }
                int pct = computePercent(stage, done, total, pdfOcr);
                progressMap.put(docId, new ProgressSnapshot(
                        docId,
                        job.knowledgeBaseId(),
                        job.fileName(),
                        stage,
                        stageLabel(stage),
                        pct,
                        done,
                        total,
                        pdfOcr,
                        null,
                        System.currentTimeMillis()
                ));
            };

            SpringAiKnowledgeBaseProvider.IndexedDocumentResult result = springAiProvider.indexDocumentBytes(
                    job.externalDatasetId(),
                    job.externalDocId(),
                    job.fileName(),
                    job.fileBytes(),
                    job.chunkSettings(),
                    listener,
                    () -> isCancelled(docId)
            );

            // 落库前再次确认文档未被删除或取消，防止遗留孤儿切片
            Optional<KnowledgeDocument> latestOpt = documentRepository.findById(docId);
            if (isCancelled(docId) || latestOpt.isEmpty()) {
                cleanupCancelled(job, true);
                return;
            }

            KnowledgeDocument latest = latestOpt.get();
            latest.setIndexingStatus("completed");
            latest.setWordCount(result.wordCount());
            latest.setTokenCount(result.tokenCount());
            if (result.fileFormat() != null && !result.fileFormat().isBlank()) {
                latest.setFileFormat(result.fileFormat());
            }
            if (result.parserType() != null && !result.parserType().isBlank()) {
                latest.setParserType(result.parserType());
            }
            latest.setIsScanned(result.scanned());
            latest.setErrorMessage(null);
            documentRepository.save(latest);

            updateKbEmbeddingCost(job.knowledgeBaseId(), result.tokenCount());

            progressMap.put(docId, new ProgressSnapshot(
                    docId,
                    job.knowledgeBaseId(),
                    job.fileName(),
                    STAGE_COMPLETED,
                    stageLabel(STAGE_COMPLETED),
                    100,
                    result.chunkCount(),
                    result.chunkCount(),
                    pdfOcr,
                    null,
                    System.currentTimeMillis()
            ));

            // 图文模式：切片就绪后发布事件提取图片并关联分块
            if (job.textImageMode() && eventPublisher != null) {
                try {
                    eventPublisher.publishEvent(new KnowledgeFigureService.DocumentUploadedEvent(
                            job.knowledgeBaseId(), docId));
                } catch (Exception e) {
                    log.warn("文档索引完成后触发图文提取事件失败 (docId={}): {}", docId, e.getMessage());
                }
            }

            // 上传时勾选了自动提取问答对：索引完成后在后台自动启动
            if (job.autoExtractQa() && qaExtractionService != null) {
                try {
                    qaExtractionService.start(job.knowledgeBaseId(), docId, null, job.actor());
                } catch (Exception e) {
                    log.warn("文档索引完成后自动启动问答对提取失败 (docId={}): {}", docId, e.getMessage());
                }
            }
        } catch (CancellationException ce) {
            log.info("文档异步索引任务已取消: docId={}, fileName={}", docId, job.fileName());
            cleanupCancelled(job, true);
        } catch (Exception e) {
            if (isCancelled(docId)) {
                cleanupCancelled(job, true);
                return;
            }
            String errMsg = buildErrorMessage(e);
            log.error("文档异步索引失败: kbId={}, docId={}, fileName={}, error={}",
                    job.knowledgeBaseId(), docId, job.fileName(), errMsg, e);
            try {
                documentRepository.findById(docId).ifPresent(failedDoc -> {
                    failedDoc.setIndexingStatus("error");
                    failedDoc.setErrorMessage(errMsg);
                    documentRepository.save(failedDoc);
                });
            } catch (Exception saveEx) {
                log.warn("更新文档失败状态异常 (docId={}): {}", docId, saveEx.getMessage());
            }
            ProgressSnapshot prev = progressMap.get(docId);
            int prevPercent = prev != null ? prev.percent() : 0;
            progressMap.put(docId, new ProgressSnapshot(
                    docId,
                    job.knowledgeBaseId(),
                    job.fileName(),
                    STAGE_FAILED,
                    stageLabel(STAGE_FAILED),
                    prevPercent,
                    prev != null ? prev.done() : 0,
                    prev != null ? prev.total() : 0,
                    pdfOcr,
                    errMsg,
                    System.currentTimeMillis()
            ));
        }
    }

    private void updateKbEmbeddingCost(String kbId, long addedTokens) {
        if (addedTokens <= 0) {
            return;
        }
        try {
            knowledgeBaseRepository.findById(kbId).ifPresent(kb -> {
                long cur = kb.getEmbeddingTokens() != null ? kb.getEmbeddingTokens() : 0L;
                kb.setEmbeddingTokens(cur + addedTokens);
                kb.setEstimatedCost(KnowledgeCostStatsDto.estimateCost(kb.getEmbeddingTokens(), kb.getRerankTokens()));
                knowledgeBaseRepository.save(kb);
            });
        } catch (Exception e) {
            log.warn("更新知识库 Embedding 成本统计失败 (kbId={}): {}", kbId, e.getMessage());
        }
    }

    private boolean isCancelled(String documentId) {
        return cancelledDocIds.contains(documentId);
    }

    private void cleanupCancelled(IndexingJob job, boolean deleteChunks) {
        if (deleteChunks && job.externalDocId() != null) {
            try {
                springAiProvider.deleteDocument(job.externalDatasetId(), job.externalDocId());
            } catch (Exception e) {
                log.warn("清理已取消文档切片失败 (docId={}): {}", job.documentId(), e.getMessage());
            }
        }
        progressMap.remove(job.documentId());
        cancelledDocIds.remove(job.documentId());
    }

    private void evictStaleSnapshots() {
        long cutoff = System.currentTimeMillis() - TERMINAL_RETENTION_MS;
        progressMap.entrySet().removeIf(entry -> {
            ProgressSnapshot s = entry.getValue();
            return s.terminal() && s.updatedAt() < cutoff;
        });
    }

    private static String buildErrorMessage(Throwable e) {
        String msg = e.getMessage();
        if (msg == null || msg.isBlank()) {
            msg = e.getClass().getSimpleName();
        }
        return msg.length() > MAX_ERROR_LEN ? msg.substring(0, MAX_ERROR_LEN) : msg;
    }

    /**
     * 按阶段计算 0–100 真实百分比：
     * - 普通文档：排队 0% → 解析 5% → 切片 10% → 向量化 10%~95% → 写入索引 97% → 完成 100%
     * - PDF 强制 OCR：排队 0% → OCR 逐页 5%~50% → 切片 52% → 向量化 52%~95% → 写入索引 97% → 完成 100%
     */
    public static int computePercent(String stage, int done, int total, boolean pdfOcr) {
        if (stage == null) {
            return 0;
        }
        return switch (stage) {
            case STAGE_QUEUED -> 0;
            case STAGE_PARSING -> 5;
            case STAGE_OCR -> {
                if (total <= 0) {
                    yield 5;
                }
                int clamped = Math.max(0, Math.min(done, total));
                yield 5 + (int) Math.round(45.0 * clamped / total);
            }
            case STAGE_CHUNKING -> pdfOcr ? 52 : 10;
            case STAGE_EMBEDDING -> {
                int start = pdfOcr ? 52 : 10;
                int span = 95 - start;
                if (total <= 0) {
                    yield start;
                }
                int clamped = Math.max(0, Math.min(done, total));
                yield start + (int) Math.round((double) span * clamped / total);
            }
            case STAGE_SAVING -> 97;
            case STAGE_COMPLETED -> 100;
            default -> 0;
        };
    }

    public static String stageLabel(String stage) {
        if (stage == null) {
            return "处理中";
        }
        return switch (stage) {
            case STAGE_QUEUED -> "排队中";
            case STAGE_PARSING -> "解析文档";
            case STAGE_OCR -> "OCR 识别";
            case STAGE_CHUNKING -> "文本切片";
            case STAGE_EMBEDDING -> "向量化";
            case STAGE_SAVING -> "写入索引";
            case STAGE_COMPLETED -> "已就绪";
            case STAGE_FAILED -> "处理异常";
            default -> "处理中";
        };
    }
}
