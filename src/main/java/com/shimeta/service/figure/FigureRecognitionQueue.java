package com.shimeta.service.figure;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeChunkFigure;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.model.KnowledgeFigureRecognition;
import com.shimeta.rag.parser.FigureExtractor;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeChunkFigureRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeFigureRecognitionRepository;
import com.shimeta.repository.KnowledgeFigureRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 图片识别后台队列：不占上传事务；识别结果按 sha256 + 方式 + 模型 + 提示词版本缓存，同一张图只识别一次。
 * 限流、超时按退避重试，超过次数标记失败，可以手动重新识别。重启后继续处理还在排队（PENDING）的图。
 */
@Component
public class FigureRecognitionQueue {

    private static final Logger log = LoggerFactory.getLogger(FigureRecognitionQueue.class);
    private static final int MAX_ATTEMPTS = 3;

    private final KnowledgeFigureRepository figureRepository;
    private final KnowledgeChunkFigureRepository linkRepository;
    private final KnowledgeFigureRecognitionRepository cacheRepository;
    private final KnowledgeBaseRepository kbRepository;
    private final KnowledgeDocumentRepository documentRepository;
    private final com.shimeta.storage.ObjectStorageService storage;
    private final FigureRecognizers recognizers;
    private final FigureDerivedChunks derived;
    private final FigurePipeline pipeline;
    private final TransactionTemplate tx;
    private final double minScore;
    private final double minRatio;
    private final int maxSide;
    private final ExecutorService executor;
    private final Set<String> queued = ConcurrentHashMap.newKeySet();

    public FigureRecognitionQueue(KnowledgeFigureRepository figureRepository, KnowledgeChunkFigureRepository linkRepository,
                                  KnowledgeFigureRecognitionRepository cacheRepository, KnowledgeBaseRepository kbRepository,
                                  KnowledgeDocumentRepository documentRepository,
                                  com.shimeta.storage.ObjectStorageService storage, FigureRecognizers recognizers,
                                  FigureDerivedChunks derived, @Lazy FigurePipeline pipeline, TransactionTemplate tx,
                                  @Value("${app.figures.match-min-score:0.2}") double minScore,
                                  @Value("${app.figures.match-min-ratio:1.2}") double minRatio,
                                  @Value("${app.figures.recognize-max-side:1568}") int maxSide,
                                  @Value("${app.figures.recognize-concurrency:1}") int concurrency) {
        this.figureRepository = figureRepository;
        this.linkRepository = linkRepository;
        this.cacheRepository = cacheRepository;
        this.kbRepository = kbRepository;
        this.documentRepository = documentRepository;
        this.storage = storage;
        this.recognizers = recognizers;
        this.derived = derived;
        this.pipeline = pipeline;
        this.tx = tx;
        this.minScore = minScore;
        this.minRatio = minRatio;
        this.maxSide = maxSide;
        this.executor = Executors.newFixedThreadPool(Math.max(1, concurrency), r -> {
            Thread t = new Thread(r, "kb-figure-recognize");
            t.setDaemon(true);
            return t;
        });
    }

    @EventListener(ApplicationReadyEvent.class)
    public void resume() {
        try {
            List<String> pending = figureRepository.findByRecognitionStatus(KnowledgeFigure.REC_PENDING).stream()
                    .map(KnowledgeFigure::getId).toList();
            if (!pending.isEmpty()) {
                log.info("继续识别上次未完成的图片 {} 张", pending.size());
                enqueue(pending);
            }
        } catch (Exception e) {
            log.warn("恢复图片识别队列失败: {}", e.getMessage());
        }
    }

    private FigureStats stats;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStats(FigureStats stats) {
        this.stats = stats;
    }

    public int queuedCount() {
        return queued.size();
    }

    public void enqueue(Collection<String> figureIds) {
        for (String id : figureIds) {
            if (queued.add(id)) {
                executor.submit(() -> {
                    try {
                        recognize(id);
                    } catch (Exception e) {
                        log.warn("识别图片失败 figure={}: {}", id, e.getMessage());
                    } finally {
                        queued.remove(id);
                    }
                });
            }
        }
    }

    private void recognize(String figureId) throws Exception {
        KnowledgeFigure f = figureRepository.findById(figureId).orElse(null);
        if (f == null || !KnowledgeFigure.REC_PENDING.equals(f.getRecognitionStatus())) {
            return;
        }
        KnowledgeBase kb = kbRepository.findById(f.getKnowledgeBaseId()).orElse(null);
        if (kb == null || !kb.textImageMode()) {
            f.setRecognitionStatus(KnowledgeFigure.REC_NONE);
            figureRepository.save(f);
            return;
        }
        FigureRecognizers.Plan plan = recognizers.plan(kb);
        if (!plan.available()) {
            f.setRecognitionStatus(KnowledgeFigure.REC_NONE);
            if (!KnowledgeFigure.LINK_LINKED.equals(f.getLinkStatus())) {
                f.setLinkStatus(KnowledgeFigure.LINK_NO_RECOGNIZER);
            }
            f.setErrorMessage(plan.reason());
            figureRepository.save(f);
            return;
        }
        byte[] image;
        try (InputStream in = storage.getObject(f.getObjectKey())) {
            image = FigureExtractor.forRecognition(in.readAllBytes(), maxSide);
        }
        String mime = "jpg".equals(FigureExtractor.sniffFormat(image)) ? "image/jpeg" : "image/png";
        List<FigureMatcher.ChunkText> chunks = pipeline.chunkTexts(f.getChunkDocumentId());
        FigureRecognizers.Recognizer used = null;
        FigureRecognizers.Result result = null;
        String error = null;
        long started = System.currentTimeMillis();
        // [0] 调用模型次数，[1] token
        long[] spent = new long[2];
        for (int i = 0; i < plan.recognizers().size(); i++) {
            FigureRecognizers.Recognizer r = plan.recognizers().get(i);
            try {
                result = cachedOrCall(kb, f, r, image, mime, spent);
                used = r;
                boolean last = i == plan.recognizers().size() - 1;
                // 先 OCR 再 VLM：OCR 字太少或比对没把握时再交给模型
                if (!last && FigureRecognizers.OCR.equals(r.kind())) {
                    // 图片库的图不关联段落：OCR 认出字就够了，不再调模型（否则每张都识别两次）
                    boolean enough = f.standalone()
                            ? result.text() != null && !result.text().isBlank()
                            : FigureMatcher.matchRecognized(result.text(), null, chunks, minScore, minRatio).matched();
                    if (!enough) {
                        continue;
                    }
                }
                break;
            } catch (RuntimeException e) {
                error = e.getMessage();
            }
        }
        if (stats != null) {
            stats.recognized(f.getDocumentId(), spent[0] > 0, spent[1], System.currentTimeMillis() - started, result == null);
        }
        if (result == null) {
            f.setRecognitionStatus(KnowledgeFigure.REC_FAILED);
            f.setErrorMessage(truncate(error, 480));
            if (!KnowledgeFigure.LINK_LINKED.equals(f.getLinkStatus())) {
                f.setLinkStatus(KnowledgeFigure.LINK_FAILED);
            }
            figureRepository.save(f);
            return;
        }
        boolean hasText = (result.text() != null && !result.text().isBlank())
                || (result.description() != null && !result.description().isBlank());
        f.setRecognizedText(result.text());
        if (!Boolean.TRUE.equals(f.getDescriptionEdited())) {
            f.setDescription(result.description());
        }
        f.setRecognizer(used.kind());
        f.setRecognizerModel(truncate(used.model(), 200));
        f.setPromptVersion(used.promptVersion());
        f.setRecognitionStatus(hasText ? KnowledgeFigure.REC_TEXT : KnowledgeFigure.REC_NO_TEXT);
        f.setErrorMessage(null);
        figureRepository.save(f);
        applyResult(figureId, chunks);
        relinkDocument(f.getDocumentId());
    }

    private FigureRecognizers.Result cachedOrCall(KnowledgeBase kb, KnowledgeFigure f, FigureRecognizers.Recognizer r,
                                                  byte[] image, String mime, long[] spent) {
        String model = truncate(r.model(), 200);
        var cached = cacheRepository.findBySha256AndRecognizerAndRecognizerModelAndPromptVersion(
                f.getSha256(), r.kind(), model, r.promptVersion());
        if (cached.isPresent()) {
            return new FigureRecognizers.Result(cached.get().getRecognizedText(), cached.get().getDescription(), 0);
        }
        FigureRecognizers.Result res = null;
        RuntimeException last = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS && res == null; attempt++) {
            try {
                res = recognizers.recognize(r, image, mime);
            } catch (RuntimeException e) {
                last = e;
                if (!retryable(e) || attempt == MAX_ATTEMPTS) {
                    break;
                }
                sleep(3000L * attempt * attempt);
            }
        }
        spent[0]++;
        if (res != null) {
            spent[1] += res.tokens();
        }
        if (res == null) {
            throw last != null ? last : new IllegalStateException("识别失败");
        }
        FigureRecognizers.Result done = res;
        tx.executeWithoutResult(s -> {
            KnowledgeFigureRecognition c = new KnowledgeFigureRecognition();
            c.setSha256(f.getSha256());
            c.setRecognizer(r.kind());
            c.setRecognizerModel(model);
            c.setPromptVersion(r.promptVersion());
            c.setRecognizedText(done.text());
            c.setDescription(done.description());
            c.setTokens(done.tokens());
            try {
                cacheRepository.save(c);
            } catch (RuntimeException e) {
                log.debug("识别缓存已存在: {}", e.getMessage());
            }
            kbRepository.findById(kb.getId()).ifPresent(k -> {
                k.setImageRecognitionCalls((k.getImageRecognitionCalls() == null ? 0 : k.getImageRecognitionCalls()) + 1);
                k.setImageRecognitionTokens((k.getImageRecognitionTokens() == null ? 0 : k.getImageRecognitionTokens()) + done.tokens());
                kbRepository.save(k);
            });
        });
        return res;
    }

    /**
     * 识别结果到位后：没有图注 / 手动关联时按文字比对关联切片，再补 M2 派生切片。
     * 沿用旧结果（重建、补识别命中缓存）时也走这里。
     */
    void applyResult(String figureId, List<FigureMatcher.ChunkText> chunks) {
        applyResult(figureId, chunks, true);
    }

    /** 本文档已识别出文字的图里反复出现的界面词（导航菜单等） */
    private java.util.Set<String> chromeTokens(String documentId) {
        return FigureMatcher.chromeTokens(figureRepository.findByDocumentIdOrderByFigureNoAsc(documentId).stream()
                .filter(x -> KnowledgeFigure.REC_TEXT.equals(x.getRecognitionStatus()))
                .map(KnowledgeFigure::getRecognizedText).toList());
    }

    /**
     * 一个文档的图都识别完以后，用完整的界面词重新比对一遍（前面识别的图当时看到的界面词还不全）。
     * 只改关联，不重建派生切片。
     */
    void relinkDocument(String documentId) {
        List<KnowledgeFigure> figures = figureRepository.findByDocumentIdOrderByFigureNoAsc(documentId);
        if (figures.isEmpty() || figures.stream().anyMatch(x -> KnowledgeFigure.REC_PENDING.equals(x.getRecognitionStatus()))) {
            return;
        }
        List<FigureMatcher.ChunkText> chunks = pipeline.chunkTexts(figures.get(0).getChunkDocumentId());
        for (KnowledgeFigure x : figures) {
            if (KnowledgeFigure.REC_TEXT.equals(x.getRecognitionStatus())) {
                applyResult(x.getId(), chunks, false);
            }
        }
        // 关联都定下来以后：知识库开了视觉复核时，复核还拿不准的图
        if (visionReview != null) {
            try {
                visionReview.autoReview(documentId);
            } catch (RuntimeException e) {
                log.warn("排队视觉复核失败 doc={}: {}", documentId, e.getMessage());
            }
        }
    }

    private FigureVisionReview visionReview;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setVisionReview(@Lazy FigureVisionReview visionReview) {
        this.visionReview = visionReview;
    }

    private void applyResult(String figureId, List<FigureMatcher.ChunkText> chunks, boolean syncDerived) {
        tx.executeWithoutResult(s -> {
            KnowledgeFigure f = figureRepository.findById(figureId).orElse(null);
            if (f == null) {
                return;
            }
            List<KnowledgeChunkFigure> links = linkRepository.findByFigureIdIn(List.of(figureId));
            if (f.standalone()) {
                // 图片数据集里的图不关联文档切片，识别完只更新它自己的检索内容
                f.setLinkStatus(KnowledgeFigure.LINK_STANDALONE);
                figureRepository.save(f);
                if (syncDerived) {
                    KnowledgeBase skb = kbRepository.findById(f.getKnowledgeBaseId()).orElse(null);
                    KnowledgeDocument sdoc = documentRepository.findById(f.getDocumentId()).orElse(null);
                    if (skb != null) {
                        boolean indexed = derived.sync(skb, sdoc, f);
                        if (sdoc != null) {
                            FigureDerivedChunks.updateImageItemCounts(sdoc, f, indexed);
                            documentRepository.save(sdoc);
                        }
                    }
                }
                return;
            }
            boolean strongLink = links.stream().anyMatch(l -> KnowledgeChunkFigure.CAPTION.equals(l.getRelationType())
                    || KnowledgeChunkFigure.MANUAL.equals(l.getRelationType())
                    || KnowledgeChunkFigure.POSITION.equals(l.getRelationType())
                    || KnowledgeChunkFigure.VLM_REVIEW.equals(l.getRelationType()))
                    || KnowledgeFigure.LINK_MANUAL_NONE.equals(f.getLinkStatus())
                    // 重建后人工关联没找回、等人重新选的，不自动关联
                    || FigureMatcher.REVIEW_REMAP.equals(f.getLinkReview());
            boolean positionOnly = !links.isEmpty() && links.stream().allMatch(l -> KnowledgeChunkFigure.POSITION.equals(l.getRelationType()))
                    && !KnowledgeFigure.LINK_MANUAL_NONE.equals(f.getLinkStatus());
            if (positionOnly) {
                refinePosition(f, links, chunks);
            }
            if (!strongLink) {
                linkRepository.deleteAutoLinks(figureId);
                if (KnowledgeFigure.REC_TEXT.equals(f.getRecognitionStatus())) {
                    FigureMatcher.MatchResult m = FigureMatcher.matchRecognized(f.getRecognizedText(), f.getDescription(),
                            chunks, minScore, minRatio, chromeTokens(f.getDocumentId()), f.getPageIndex());
                    if (m.matched()) {
                        String type = FigureRecognizers.OCR.equals(f.getRecognizer()) ? KnowledgeChunkFigure.OCR : KnowledgeChunkFigure.VLM;
                        for (FigureMatcher.Scored sc : m.linked()) {
                            linkRepository.save(new KnowledgeChunkFigure(sc.chunkId(), figureId, type, sc.score()));
                        }
                        f.setLinkStatus(KnowledgeFigure.LINK_LINKED);
                    } else {
                        f.setLinkStatus("NO_TEXT".equals(m.reason()) ? KnowledgeFigure.LINK_NO_TEXT : KnowledgeFigure.LINK_NO_MATCH);
                    }
                    // 取到了紧前紧后正文却找不到所在分块、只靠图里文字关联的，列入待确认
                    boolean hasAnchors = f.getAnchorBefore() != null || f.getAnchorAfter() != null;
                    FigureEvidence.recordText(f, m, m.matched() && hasAnchors && pipeline.positionLinkEnabled()
                            ? FigureMatcher.REVIEW_NO_BEFORE : null);
                } else if (KnowledgeFigure.REC_NO_TEXT.equals(f.getRecognitionStatus())) {
                    f.setLinkStatus(KnowledgeFigure.LINK_NO_TEXT);
                    FigureEvidence.record(f, "NONE", null, List.of(), List.of("没有图注，找不到所在位置，图里也没识别出文字"));
                }
                figureRepository.save(f);
            }
            if (!syncDerived) {
                return;
            }
            KnowledgeBase kb = kbRepository.findById(f.getKnowledgeBaseId()).orElse(null);
            KnowledgeDocument doc = documentRepository.findById(f.getDocumentId()).orElse(null);
            if (kb != null) {
                derived.sync(kb, doc, f);
            }
        });
    }

    /**
     * 按位置关联的图识别出文字后：文字比对最像的分块就在紧前 / 紧后正文所在分块旁边时，改关联到它。
     * 每次都从紧前紧后正文重新算位置，界面词变了（文档识别完后重比）也能得到稳定结果。
     */
    private void refinePosition(KnowledgeFigure f, List<KnowledgeChunkFigure> links, List<FigureMatcher.ChunkText> chunks) {
        FigureMatcher.MatchResult m = KnowledgeFigure.REC_TEXT.equals(f.getRecognitionStatus())
                ? FigureMatcher.matchRecognized(f.getRecognizedText(), f.getDescription(),
                        chunks, minScore, minRatio, chromeTokens(f.getDocumentId()), f.getPageIndex())
                : null;
        FigureMatcher.PositionDecision d = FigureMatcher.decidePosition(f.getAnchorBefore(), f.getAnchorAfter(), m, chunks, f.getPageIndex(), f.getSectionTitle());
        String target = d.chunkId();
        if (target == null) {
            return;
        }
        FigureEvidence.record(f, d);
        figureRepository.save(f);
        if (links.size() == 1 && target.equals(links.get(0).getChunkId())) {
            return;
        }
        linkRepository.deleteAll(links);
        linkRepository.flush();
        linkRepository.save(new KnowledgeChunkFigure(target, f.getId(), KnowledgeChunkFigure.POSITION, 1.0));
    }

    static boolean retryable(RuntimeException e) {
        String m = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        return m.contains("429") || m.contains("timeout") || m.contains("timed out") || m.contains("超时")
                || m.contains("rate limit") || m.contains("503") || m.contains("502");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
