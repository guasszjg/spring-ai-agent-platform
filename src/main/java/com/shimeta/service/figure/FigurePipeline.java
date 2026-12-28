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

    /** 排队中被取消的文档：轮到它时直接跳过；正在取的，替换前放弃 */
    private final java.util.Set<String> cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public void submit(String kbId, String documentId) {
        extracting.add(documentId);
        cancelled.remove(documentId);
        markTask(documentId, "QUEUED");
        executor.submit(() -> {
            try {
                if (cancelled.remove(documentId)) {
                    log.info("取图已取消 doc={}", documentId);
                    return;
                }
                markTask(documentId, "RUNNING");
                process(kbId, documentId);
            } catch (Exception e) {
                log.warn("处理文档图片失败 kb={} doc={}: {}", kbId, documentId, e.getMessage(), e);
            } finally {
                extracting.remove(documentId);
                markTask(documentId, null);
            }
        });
    }

    /** 取消排队或正在取图的文档；返回取消了几个 */
    public int cancel(java.util.Collection<String> documentIds) {
        int n = 0;
        for (String id : documentIds) {
            if (extracting.contains(id)) {
                cancelled.add(id);
                n++;
            }
        }
        return n;
    }

    /** 取图任务状态存库（QUEUED / RUNNING / 空），进程重启后把没做完的重新排队 */
    private void markTask(String documentId, String state) {
        try {
            tx.executeWithoutResult(s -> documentRepository.updateFigureTask(documentId, state));
        } catch (RuntimeException e) {
            log.debug("记取图任务状态失败 doc={}: {}", documentId, e.getMessage());
        }
    }

    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void resumeUnfinished() {
        try {
            List<KnowledgeDocument> docs = documentRepository.findByFigureTaskIsNotNull();
            for (KnowledgeDocument d : docs) {
                submit(d.getKnowledgeBaseId(), d.getId());
            }
            if (!docs.isEmpty()) {
                log.info("重启后继续取图：{} 个文档", docs.size());
            }
        } catch (RuntimeException e) {
            log.warn("恢复取图任务失败: {}", e.getMessage());
        }
    }

    private FigureStats stats;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStats(FigureStats stats) {
        this.stats = stats;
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

    /** 每张图在本文档里是「这张图（sha256）的第几次出现」：重新取图后按它把人工决定还给同一处 */
    static Map<String, String> occurrenceKeys(List<KnowledgeFigure> figures) {
        Map<String, Integer> seen = new HashMap<>();
        Map<String, String> out = new HashMap<>();
        for (KnowledgeFigure f : figures) {
            int k = seen.merge(f.getSha256(), 1, Integer::sum);
            out.put(f.getId(), f.getSha256() + "#" + k);
        }
        return out;
    }

    /** 上次没找回的人工关联：存在关联依据的 lost 里（分块开头、结尾、操作人） */
    private static List<KnowledgeChunkFigure> pendingRemaps(KnowledgeFigure o) {
        List<KnowledgeChunkFigure> out = new ArrayList<>();
        Map<String, Object> ev = FigureEvidence.read(o.getLinkEvidence());
        if (ev != null && ev.get("lost") instanceof List<?> lost) {
            for (Object x : lost) {
                if (x instanceof Map<?, ?> m) {
                    KnowledgeChunkFigure l = new KnowledgeChunkFigure(String.valueOf(m.get("chunkId")), o.getId(), KnowledgeChunkFigure.MANUAL, 1.0);
                    l.setChunkHead(m.get("head") == null ? null : String.valueOf(m.get("head")));
                    l.setChunkTail(m.get("tail") == null ? null : String.valueOf(m.get("tail")));
                    l.setDecidedBy(m.get("by") == null ? null : String.valueOf(m.get("by")));
                    out.add(l);
                }
            }
        }
        return out;
    }

    /**
     * 把原来的人工关联还给新取出的图：分块还在就照旧；分块重建了按开头结尾找回唯一的新分块；
     * 找不到或有多段一样时不自动改挂，列入待确认（REMAP），把可能的几段作为候选。
     */
    private void restoreManual(KnowledgeFigure f, List<KnowledgeChunkFigure> manual, List<FigureMatcher.ChunkText> chunks,
                               java.util.Set<String> chunkIds, Map<String, String> contentOf) {
        List<String> restored = new ArrayList<>();
        List<FigureMatcher.Candidate> candidates = new ArrayList<>();
        List<Map<String, Object>> lost = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        int remapped = 0;
        for (KnowledgeChunkFigure m : manual) {
            String target = chunkIds.contains(m.getChunkId()) ? m.getChunkId() : null;
            if (target == null) {
                FigureMatcher.Remap r = FigureMatcher.remap(m.getChunkHead(), m.getChunkTail(), chunks);
                target = r.chunkId();
                if (target == null) {
                    for (String o : r.options()) {
                        candidates.add(new FigureMatcher.Candidate(o, "SUGGEST", null));
                    }
                    Map<String, Object> lm = new HashMap<>();
                    lm.put("chunkId", m.getChunkId());
                    lm.put("head", m.getChunkHead());
                    lm.put("tail", m.getChunkTail());
                    lm.put("by", m.getDecidedBy());
                    lost.add(lm);
                    notes.add(r.options().isEmpty() ? "分块重建后找不到人工关联的那一段：" + preview(m.getChunkHead())
                            : "分块重建后有几段都像人工关联的那一段，请选一段：" + preview(m.getChunkHead()));
                    continue;
                }
                remapped++;
            }
            if (restored.contains(target)) {
                continue;
            }
            restored.add(target);
            KnowledgeChunkFigure l = new KnowledgeChunkFigure(target, f.getId(), KnowledgeChunkFigure.MANUAL, 1.0);
            l.decided(contentOf.get(target), m.getDecidedBy(), m.getDecidedAt());
            linkRepository.save(l);
            candidates.add(0, new FigureMatcher.Candidate(target, "MANUAL", null));
            if (f.getDecidedAt() == null || m.getDecidedAt() != null && m.getDecidedAt().isAfter(f.getDecidedAt())) {
                f.setDecidedBy(m.getDecidedBy());
                f.setDecidedAt(m.getDecidedAt());
            }
        }
        if (remapped > 0) {
            notes.add(0, "分块重建后按原来那一段的开头结尾找回了 " + remapped + " 处人工关联");
        } else if (lost.isEmpty()) {
            notes.add("人工关联过，重新取图后保留");
        }
        f.setLinkStatus(restored.isEmpty() ? KnowledgeFigure.LINK_NO_MATCH : KnowledgeFigure.LINK_LINKED);
        FigureEvidence.record(f, "MANUAL", lost.isEmpty() ? null : FigureMatcher.REVIEW_REMAP, candidates, notes);
        if (!lost.isEmpty()) {
            FigureEvidence.putLost(f, lost);
        }
    }

    private static String preview(String head) {
        return head == null ? "（没有记录）" : "「" + (head.length() > 24 ? head.substring(0, 24) + "…" : head) + "」";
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
     * 分块开头、结尾在 PDF 哪一页（0 起），只做关联时的位置佐证。存在分块表（V79 page_start / page_end），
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
        long started = System.currentTimeMillis();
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
        // 同一张图的同一次出现沿用原来的图片 ID：历史对话、分享页里保存的配图重新取图后仍能打开
        Map<String, String> oldIdByKey = new HashMap<>();
        occurrenceKeys(old).forEach((id, key) -> oldIdByKey.put(key, id));
        Map<String, Integer> seenSha = new HashMap<>();
        for (FigureExtractor.ExtractedFigure ef : extraction.figures()) {
            KnowledgeFigure f = new KnowledgeFigure();
            int nth = seenSha.merge(ef.sha256(), 1, Integer::sum);
            String keep = oldIdByKey.get(ef.sha256() + "#" + nth);
            f.setId(keep != null ? keep : "fig-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 20));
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
            // 文件名带随机后缀：沿用 ID 时新旧文件不重名，换完再删旧文件不会删到新的
            String base = "kb/" + kbId + "/docs/" + documentId + "/figures/" + f.getId() + "-"
                    + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 8);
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
        java.util.Set<String> chunkIdsAtStart = chunkIdSet(doc.getExternalDocId());
        List<FigureMatcher.ChunkText> chunks = chunkTexts(doc.getExternalDocId());
        boolean recognizerAvailable = recognizers.plan(kb).available();
        List<String> toRecognize = new ArrayList<>();
        // 人工决定跟着图片的每一次出现走：同一张图（sha256）第 k 次出现原来的手动关联、「手动取消全部关联」保留下来。
        // 分块重建后分块 ID 变了：按人工关联时记下的分块开头结尾找回新分块，找不到或分不出来时不自动改挂，列入待确认
        Map<String, List<KnowledgeChunkFigure>> manualByKey = new HashMap<>();
        Map<String, KnowledgeFigure> manualNoneByKey = new HashMap<>();
        if (!old.isEmpty()) {
            Map<String, String> keyOfOld = occurrenceKeys(old);
            for (KnowledgeFigure o : old) {
                if (KnowledgeFigure.LINK_MANUAL_NONE.equals(o.getLinkStatus())) {
                    manualNoneByKey.put(keyOfOld.get(o.getId()), o);
                }
            }
            for (KnowledgeChunkFigure l : linkRepository.findByFigureIdIn(keyOfOld.keySet())) {
                if (KnowledgeChunkFigure.MANUAL.equals(l.getRelationType())) {
                    manualByKey.computeIfAbsent(keyOfOld.get(l.getFigureId()), k -> new ArrayList<>()).add(l);
                }
            }
            // 上次重建后没找回、还在待确认的人工关联，再试一次
            for (KnowledgeFigure o : old) {
                if (FigureMatcher.REVIEW_REMAP.equals(o.getLinkReview()) && !manualByKey.containsKey(keyOfOld.get(o.getId()))) {
                    manualByKey.put(keyOfOld.get(o.getId()), pendingRemaps(o));
                }
            }
        }
        Map<String, String> keyOfNew = occurrenceKeys(created);
        java.util.Set<String> chunkIds = new java.util.HashSet<>();
        chunks.forEach(c -> chunkIds.add(c.id()));
        Map<String, String> contentOf = new HashMap<>();
        if (!manualByKey.isEmpty()) {
            for (var row : chunkRepository.findRowsByDocumentId(doc.getExternalDocId())) {
                contentOf.put(row.getId(), row.getContent());
            }
        }
        Map<String, Integer> numberCounts = FigureMatcher.figureNumberCounts(created.stream().map(KnowledgeFigure::getCaption).toList());
        // 先把新图片、新关联都算好，最后在一个事务里替换。写入前核对分块没变（取图期间文档又重建了就放弃这次，
        // 重建事件会再排一次），失败时删掉这次上传的文件，旧图片和人工决定原样保留
        boolean[] switched = {false};
        if (cancelled.remove(documentId)) {
            created.forEach(this::deleteFiles);
            log.info("取图已取消，保留原来的图片 doc={}", doc.getName());
            return;
        }
        try {
            tx.executeWithoutResult(status -> {
            if (!chunkIdsAtStart.equals(chunkIdSet(doc.getExternalDocId()))) {
                log.info("取图期间分块变了，放弃这次结果 doc={}", doc.getName());
                return;
            }
            switched[0] = true;
            List<String> oldIds = old.stream().map(KnowledgeFigure::getId).toList();
            if (!oldIds.isEmpty()) {
                linkRepository.deleteByFigureIdIn(oldIds);
                derived.delete(kbId, oldIds);
                figureRepository.deleteAllById(oldIds);
                // 新图可能沿用旧 ID：先把删除落库，再插入
                figureRepository.flush();
                linkRepository.flush();
            }
            for (KnowledgeFigure f : created) {
                String key = keyOfNew.get(f.getId());
                List<KnowledgeChunkFigure> manual = manualByKey.getOrDefault(key, List.of());
                KnowledgeFigure none = manualNoneByKey.get(key);
                if (!manual.isEmpty()) {
                    restoreManual(f, manual, chunks, chunkIds, contentOf);
                    figureRepository.save(f);
                    continue;
                }
                if (none != null) {
                    f.setLinkStatus(KnowledgeFigure.LINK_MANUAL_NONE);
                    f.setDecidedBy(none.getDecidedBy());
                    f.setDecidedAt(none.getDecidedAt());
                    FigureEvidence.record(f, "MANUAL", null, List.of(), List.of("人工取消过关联，重新取图后保留"));
                    figureRepository.save(f);
                    continue;
                }
                List<String> hits = FigureMatcher.captionMatches(f.getCaption(), chunks, f.getPageIndex(),
                        FigureMatcher.figureNumber(f.getCaption()).map(n -> numberCounts.getOrDefault(n, 0) <= 1).orElse(true));
                FigureMatcher.PositionDecision byPosition = hits.isEmpty() && positionLink
                        ? FigureMatcher.decidePosition(f.getAnchorBefore(), f.getAnchorAfter(), null, chunks, f.getPageIndex(), f.getSectionTitle())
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
        } catch (RuntimeException e) {
            switched[0] = false;
            created.forEach(this::deleteFiles);
            throw e;
        }
        if (!switched[0]) {
            created.forEach(this::deleteFiles);
            return;
        }
        for (KnowledgeFigure f : old) {
            deleteFiles(f);
        }
        if (stats != null) {
            stats.extracted(documentId, System.currentTimeMillis() - started, created.size());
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

    private java.util.Set<String> chunkIdSet(String chunkDocumentId) {
        java.util.Set<String> out = new java.util.HashSet<>();
        if (chunkDocumentId != null) {
            // 只看正文分块：图片派生切片在识别线程里随时会增删，不算分块变了
            chunkRepository.findPagesByDocumentId(chunkDocumentId).stream()
                    .filter(r -> r.getFigureId() == null).forEach(r -> out.add(r.getId()));
        }
        return out;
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
