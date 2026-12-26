package com.shimeta.service.figure;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeChunkFigure;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.rag.parser.FigureExtractor;
import com.shimeta.rag.pipeline.DocumentChunker;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeChunkFigureRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeFigureRepository;
import com.shimeta.storage.ObjectStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 图文知识库 M1：文档文字入库（事务提交）之后在后台取出图片、保存原图和缩略图、按图注关联切片；
 * 没有图注的图交给识别队列。纯文字模式的知识库什么都不做。
 */
@Component
public class FigurePipeline {

    private static final Logger log = LoggerFactory.getLogger(FigurePipeline.class);

    private final KnowledgeBaseRepository kbRepository;
    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeFigureRepository figureRepository;
    private final KnowledgeChunkFigureRepository linkRepository;
    private final KnowledgeDocumentChunkRepository chunkRepository;
    private final ObjectStorageService storage;
    private final FigureRecognitionQueue queue;
    private final FigureDerivedChunks derived;
    private final FigureRecognizers recognizers;
    private final TransactionTemplate tx;
    private final int defaultLimit;
    /** 按图片紧前、紧后的正文关联（第一批，默认开）；关掉后只用图注和识别文字 */
    private final boolean positionLink;

    public boolean positionLinkEnabled() {
        return positionLink;
    }
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kb-figure-extract");
        t.setDaemon(true);
        return t;
    });

    public FigurePipeline(KnowledgeBaseRepository kbRepository, KnowledgeDocumentRepository documentRepository,
                          KnowledgeFigureRepository figureRepository, KnowledgeChunkFigureRepository linkRepository,
                          KnowledgeDocumentChunkRepository chunkRepository, ObjectStorageService storage,
                          FigureRecognitionQueue queue, FigureDerivedChunks derived, FigureRecognizers recognizers,
                          TransactionTemplate tx, @Value("${app.figures.max-per-document:200}") int defaultLimit,
                          @Value("${app.figures.position-link:true}") boolean positionLink) {
        this.positionLink = positionLink;
        this.kbRepository = kbRepository;
        this.documentRepository = documentRepository;
        this.figureRepository = figureRepository;
        this.linkRepository = linkRepository;
        this.chunkRepository = chunkRepository;
        this.storage = storage;
        this.queue = queue;
        this.derived = derived;
        this.recognizers = recognizers;
        this.tx = tx;
        this.defaultLimit = defaultLimit;
    }

    /** 排队或正在提取图片的文档（文档列表上显示「提取图片中」） */
    private final java.util.Set<String> extracting = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public boolean isExtracting(String documentId) {
        return extracting.contains(documentId);
    }

    public void submit(String kbId, String documentId) {
        extracting.add(documentId);
        executor.submit(() -> {
            try {
                process(kbId, documentId);
            } catch (Exception e) {
                log.warn("处理文档图片失败 kb={} doc={}: {}", kbId, documentId, e.getMessage(), e);
            } finally {
                extracting.remove(documentId);
            }
        });
    }

    /** 在取图线程上排队执行（和取图串行，避免同时改同一批图片切片） */
    public void runAsync(Runnable task) {
        executor.submit(() -> {
            try {
                task.run();
            } catch (Exception e) {
                log.warn("图片后台任务失败: {}", e.getMessage(), e);
            }
        });
    }

    /** 本文档的切片（比对用 上下文标题 + 正文），不加载向量 */
    List<FigureMatcher.ChunkText> chunkTexts(String chunkDocumentId) {
        List<FigureMatcher.ChunkText> out = new ArrayList<>();
        if (chunkDocumentId == null) {
            return out;
        }
        var rows = chunkRepository.findRowsByDocumentId(chunkDocumentId);
        Map<String, Integer[]> pages = chunkPages(chunkDocumentId, rows);
        for (var row : rows) {
            if (Boolean.FALSE.equals(row.getEnabled())) {
                continue;
            }
            Integer[] range = pages.get(row.getId());
            out.add(new FigureMatcher.ChunkText(row.getId(), row.getParentChunkId(),
                    row.getChunkIndex() == null ? 0 : row.getChunkIndex(),
                    DocumentChunker.indexText(row.getContextTitle(), row.getContent()),
                    range == null ? null : range[0], range == null ? null : range[1]));
        }
        return out;
    }

    /** 分块页码范围：按文档缓存，分块变了（重建）就重新读 */
    private final Map<String, Map<String, Integer[]>> pageCache = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 分块开头、结尾在 PDF 哪一页（0 起），只做关联时的位置佐证。存在分块表（V78 page_start / page_end），
     * 有分块还没算过（新上传、重建、新增派生切片）时读一次 PDF 重算整份文档并写回；-1 表示找过没找到。
     */
    private Map<String, Integer[]> chunkPages(String chunkDocumentId, List<KnowledgeDocumentChunkRepository.ChunkRow> rows) {
        Map<String, Integer[]> cached = pageCache.get(chunkDocumentId);
        if (cached != null && (rows.isEmpty() || cached.containsKey(rows.get(0).getId()) || cached.isEmpty())) {
            return cached;
        }
        Map<String, Integer[]> out = new HashMap<>();
        boolean complete = !rows.isEmpty();
        for (var pr : chunkRepository.findPagesByDocumentId(chunkDocumentId)) {
            if (pr.getPageStart() == null) {
                complete = false;
            } else if (pr.getPageStart() >= 0) {
                out.put(pr.getId(), new Integer[]{pr.getPageStart(), pr.getPageEnd() == null || pr.getPageEnd() < 0 ? pr.getPageStart() : pr.getPageEnd()});
            }
        }
        if (!complete) {
            Map<String, Integer[]> computed = computePages(chunkDocumentId, rows);
            if (computed != null) {
                out = computed;
            }
        }
        if (pageCache.size() > 50) {
            pageCache.clear();
        }
        pageCache.put(chunkDocumentId, out);
        return out;
    }

    /** 读 PDF 按分块顺序算页码范围并写回分块表；不是 PDF 或读不到时返回 null */
    private Map<String, Integer[]> computePages(String chunkDocumentId, List<KnowledgeDocumentChunkRepository.ChunkRow> rows) {
        try {
            KnowledgeDocument doc = documentRepository.findByExternalDocId(chunkDocumentId).orElse(null);
            if (doc == null || doc.getName() == null || !doc.getName().toLowerCase().endsWith(".pdf")
                    || doc.getObjectKey() == null || !storage.exists(doc.getObjectKey())) {
                return null;
            }
            byte[] bytes;
            try (InputStream in = storage.getObject(doc.getObjectKey())) {
                bytes = in.readAllBytes();
            }
            List<String> pageTexts = new ArrayList<>();
            try (var pdf = org.apache.pdfbox.Loader.loadPDF(bytes)) {
                var stripper = new org.apache.pdfbox.text.PDFTextStripper();
                stripper.setSortByPosition(true);
                for (int pg = 1; pg <= pdf.getNumberOfPages(); pg++) {
                    stripper.setStartPage(pg);
                    stripper.setEndPage(pg);
                    pageTexts.add(stripper.getText(pdf).replaceAll("\\s+", ""));
                }
            }
            Integer[][] ranges = FigureMatcher.chunkPageRanges(pageTexts, rows.stream()
                    .map(KnowledgeDocumentChunkRepository.ChunkRow::getContent).toList());
            Map<String, Integer[]> out = new HashMap<>();
            tx.executeWithoutResult(s -> {
                for (int i = 0; i < rows.size(); i++) {
                    Integer start = ranges[i][0];
                    Integer end = ranges[i][1];
                    chunkRepository.updatePages(rows.get(i).getId(), start == null ? -1 : start, end == null ? -1 : end);
                    if (start != null) {
                        out.put(rows.get(i).getId(), new Integer[]{start, end == null ? start : end});
                    }
                }
            });
            return out;
        } catch (Exception e) {
            log.debug("计算分块页码失败 doc={}: {}", chunkDocumentId, e.getMessage());
            return null;
        }
    }

    /** 取出图片并替换这个文档原来的图片（重建时保留管理员改过的图注和启停） */
    void process(String kbId, String documentId) throws Exception {
        KnowledgeBase kb = kbRepository.findById(kbId).orElse(null);
        KnowledgeDocument doc = documentRepository.findById(documentId).orElse(null);
        if (kb == null || doc == null || !kb.textImageMode() || !"SPRING_AI".equalsIgnoreCase(kb.getProvider())
                || !FigureExtractor.supports(doc.getName()) || doc.getObjectKey() == null || !storage.exists(doc.getObjectKey())) {
            return;
        }
        byte[] bytes;
        try (InputStream in = storage.getObject(doc.getObjectKey())) {
            bytes = in.readAllBytes();
        }
        int limit = kb.getImageLimit() != null && kb.getImageLimit() > 0 ? kb.getImageLimit() : defaultLimit;
        FigureExtractor.Extraction extraction = FigureExtractor.extract(bytes, doc.getName(), limit);
        bytes = null;
        log.info("文档图片提取 kb={} doc={}: 内容图 {} 张，装饰图 {}，过小 {}，无法读取 {}，超出上限 {}", kbId, doc.getName(),
                extraction.figures().size(), extraction.decorative(), extraction.tooSmall(), extraction.failed(), extraction.overLimit());
        String skipStats = String.format("{\"decorative\":%d,\"tooSmall\":%d,\"failed\":%d,\"overLimit\":%d}",
                extraction.decorative(), extraction.tooSmall(), extraction.failed(), extraction.overLimit());
        tx.executeWithoutResult(s -> documentRepository.updateFigureSkipStats(documentId, skipStats));

        List<KnowledgeFigure> old = figureRepository.findByDocumentIdOrderByFigureNoAsc(documentId);
        Map<String, KnowledgeFigure> oldBySha = new HashMap<>();
        for (KnowledgeFigure f : old) {
            oldBySha.putIfAbsent(f.getSha256(), f);
        }
        List<KnowledgeFigure> created = new ArrayList<>();
        int no = 0;
        for (FigureExtractor.ExtractedFigure ef : extraction.figures()) {
            KnowledgeFigure f = new KnowledgeFigure();
            f.setId("fig-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 20));
            f.setKnowledgeBaseId(kbId);
            f.setDocumentId(documentId);
            f.setChunkDocumentId(doc.getExternalDocId());
            f.setFigureNo(++no);
            f.setSha256(ef.sha256());
            f.setMimeType(ef.mimeType());
            f.setWidth(ef.width());
            f.setHeight(ef.height());
            f.setSizeBytes((long) ef.bytes().length);
            f.setPageIndex(ef.pageIndex());
            f.setSectionTitle(ef.sectionTitle());
            f.setCaption(ef.caption());
            f.setPosTop(ef.posTop());
            f.setPosBottom(ef.posBottom());
            f.setAnchorBefore(ef.anchorBefore());
            f.setAnchorAfter(ef.anchorAfter());
            String base = "kb/" + kbId + "/docs/" + documentId + "/figures/" + f.getId();
            String ext = "image/png".equals(ef.mimeType()) ? ".png" : ".jpg";
            storage.putObject(base + ext, new ByteArrayInputStream(ef.bytes()), ef.bytes().length, ef.mimeType());
            f.setObjectKey(base + ext);
            byte[] thumb = FigureExtractor.thumbnail(ef.bytes(), 360);
            if (thumb != null) {
                storage.putObject(base + "_thumb.jpg", new ByteArrayInputStream(thumb), thumb.length, "image/jpeg");
                f.setThumbnailKey(base + "_thumb.jpg");
            }
            KnowledgeFigure prev = oldBySha.get(ef.sha256());
            if (prev != null) {
                f.setEnabled(prev.getEnabled());
                if (Boolean.TRUE.equals(prev.getCaptionEdited())) {
                    f.setCaption(prev.getCaption());
                    f.setCaptionEdited(true);
                }
                // 同一张图已经识别过：沿用结果，不再调用识别器
                if (KnowledgeFigure.REC_TEXT.equals(prev.getRecognitionStatus())
                        || KnowledgeFigure.REC_NO_TEXT.equals(prev.getRecognitionStatus())) {
                    f.setRecognitionStatus(prev.getRecognitionStatus());
                    f.setRecognizedText(prev.getRecognizedText());
                    f.setDescription(prev.getDescription());
                    f.setRecognizer(prev.getRecognizer());
                    f.setRecognizerModel(prev.getRecognizerModel());
                    f.setPromptVersion(prev.getPromptVersion());
                }
            }
            created.add(f);
        }

        pageCache.remove(doc.getExternalDocId());
        List<FigureMatcher.ChunkText> chunks = chunkTexts(doc.getExternalDocId());
        boolean recognizerAvailable = recognizers.plan(kb).available();
        List<String> toRecognize = new ArrayList<>();
        // 人工决定跟着图片走：同一张图（按 sha256，第一次出现）原来的手动关联和「手动取消全部关联」保留下来
        Map<String, List<String>> manualBySha = new HashMap<>();
        java.util.Set<String> manualNoneSha = new java.util.HashSet<>();
        if (!old.isEmpty()) {
            Map<String, String> shaOfOld = new HashMap<>();
            for (KnowledgeFigure o : old) {
                shaOfOld.put(o.getId(), o.getSha256());
                if (KnowledgeFigure.LINK_MANUAL_NONE.equals(o.getLinkStatus())) {
                    manualNoneSha.add(o.getSha256());
                }
            }
            for (KnowledgeChunkFigure l : linkRepository.findByFigureIdIn(shaOfOld.keySet())) {
                if (KnowledgeChunkFigure.MANUAL.equals(l.getRelationType())) {
                    manualBySha.computeIfAbsent(shaOfOld.get(l.getFigureId()), k -> new ArrayList<>()).add(l.getChunkId());
                }
            }
        }
        java.util.Set<String> chunkIds = new java.util.HashSet<>();
        chunks.forEach(c -> chunkIds.add(c.id()));
        java.util.Set<String> manualApplied = new java.util.HashSet<>();
        Map<String, Integer> numberCounts = FigureMatcher.figureNumberCounts(created.stream().map(KnowledgeFigure::getCaption).toList());
        tx.executeWithoutResult(status -> {
            List<String> oldIds = old.stream().map(KnowledgeFigure::getId).toList();
            if (!oldIds.isEmpty()) {
                linkRepository.deleteByFigureIdIn(oldIds);
                derived.delete(kbId, oldIds);
                figureRepository.deleteAllById(oldIds);
            }
            for (KnowledgeFigure f : created) {
                boolean firstOfSha = manualApplied.add(f.getSha256());
                List<String> manual = firstOfSha ? manualBySha.getOrDefault(f.getSha256(), List.of()).stream()
                        .filter(chunkIds::contains).toList() : List.of();
                if (!manual.isEmpty() || firstOfSha && manualNoneSha.contains(f.getSha256())) {
                    for (String chunkId : manual) {
                        linkRepository.save(new KnowledgeChunkFigure(chunkId, f.getId(), KnowledgeChunkFigure.MANUAL, 1.0));
                    }
                    f.setLinkStatus(manual.isEmpty() ? KnowledgeFigure.LINK_MANUAL_NONE : KnowledgeFigure.LINK_LINKED);
                    FigureEvidence.record(f, "MANUAL", null, manual.stream().map(id -> new FigureMatcher.Candidate(id, "MANUAL", null)).toList(),
                            List.of(manual.isEmpty() ? "人工取消过关联，重新取图后保留" : "人工关联过，重新取图后保留"));
                    figureRepository.save(f);
                    continue;
                }
                List<String> hits = FigureMatcher.captionMatches(f.getCaption(), chunks, f.getPageIndex(),
                        FigureMatcher.figureNumber(f.getCaption()).map(n -> numberCounts.getOrDefault(n, 0) <= 1).orElse(true));
                FigureMatcher.PositionDecision byPosition = hits.isEmpty() && positionLink
                        ? FigureMatcher.decidePosition(f.getAnchorBefore(), f.getAnchorAfter(), null, chunks, f.getPageIndex())
                        : null;
                if (!hits.isEmpty()) {
                    for (String chunkId : hits) {
                        linkRepository.save(new KnowledgeChunkFigure(chunkId, f.getId(), KnowledgeChunkFigure.CAPTION, 1.0));
                    }
                    f.setLinkStatus(KnowledgeFigure.LINK_LINKED);
                    FigureEvidence.record(f, "CAPTION", null, hits.stream().map(id -> new FigureMatcher.Candidate(id, "CAPTION", null)).toList(),
                            List.of("图注或图号引用命中"));
                } else if (byPosition != null && byPosition.chunkId() != null) {
                    // 按位置：不用等识别，取图后马上关联（识别出文字后再校正，见 FigureRecognitionQueue.refinePosition）
                    linkRepository.save(new KnowledgeChunkFigure(byPosition.chunkId(), f.getId(), KnowledgeChunkFigure.POSITION, 1.0));
                    f.setLinkStatus(KnowledgeFigure.LINK_LINKED);
                    FigureEvidence.record(f, byPosition);
                    if (KnowledgeFigure.REC_NONE.equals(f.getRecognitionStatus()) && recognizerAvailable) {
                        f.setRecognitionStatus(KnowledgeFigure.REC_PENDING);
                    }
                } else if (KnowledgeFigure.REC_TEXT.equals(f.getRecognitionStatus())
                        || KnowledgeFigure.REC_NO_TEXT.equals(f.getRecognitionStatus())) {
                    f.setLinkStatus(KnowledgeFigure.LINK_PENDING);
                } else if (recognizerAvailable) {
                    f.setRecognitionStatus(KnowledgeFigure.REC_PENDING);
                    f.setLinkStatus(KnowledgeFigure.LINK_PENDING);
                } else {
                    f.setLinkStatus(KnowledgeFigure.LINK_NO_RECOGNIZER);
                }
                figureRepository.save(f);
                // M2 要检索图片文字时，有图注的图也识别一次（图注之外的小字）
                if (KnowledgeFigure.REC_NONE.equals(f.getRecognitionStatus()) && recognizerAvailable
                        && Boolean.TRUE.equals(kb.getImageTextRetrievalEnabled())) {
                    f.setRecognitionStatus(KnowledgeFigure.REC_PENDING);
                    figureRepository.save(f);
                }
                if (KnowledgeFigure.REC_PENDING.equals(f.getRecognitionStatus())) {
                    toRecognize.add(f.getId());
                }
            }
        });
        for (KnowledgeFigure f : old) {
            deleteFiles(f);
        }
        // 沿用了旧识别结果的图：直接比对关联、补派生切片
        for (KnowledgeFigure f : created) {
            if (!KnowledgeFigure.REC_PENDING.equals(f.getRecognitionStatus())
                    && !KnowledgeFigure.REC_NONE.equals(f.getRecognitionStatus())) {
                queue.applyResult(f.getId(), chunks);
            }
        }
        queue.enqueue(toRecognize);
    }

    void deleteFiles(KnowledgeFigure f) {
        for (String key : new String[]{f.getObjectKey(), f.getThumbnailKey()}) {
            if (key == null) {
                continue;
            }
            try {
                storage.deleteObject(key);
            } catch (Exception e) {
                log.debug("删除图片文件失败 {}: {}", key, e.getMessage());
            }
        }
    }

    /** 文档删除：图片记录、关联、派生切片和文件一起删 */
    public void deleteByChunkDocument(String kbId, String chunkDocumentId) {
        executor.submit(() -> {
            try {
                List<KnowledgeFigure> figures = figureRepository.findByChunkDocumentId(chunkDocumentId);
                if (figures.isEmpty()) {
                    return;
                }
                List<String> ids = figures.stream().map(KnowledgeFigure::getId).toList();
                tx.executeWithoutResult(s -> {
                    linkRepository.deleteByFigureIdIn(ids);
                    derived.delete(kbId, ids);
                    figureRepository.deleteAllById(ids);
                });
                figures.forEach(this::deleteFiles);
            } catch (Exception e) {
                log.warn("删除文档图片失败 doc={}: {}", chunkDocumentId, e.getMessage());
            }
        });
    }
}
