package com.shimeta.service.figure;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.rag.parser.FigureExtractor;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeFigureRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.KnowledgeBaseService;
import com.shimeta.service.ResourceAuthorizationService;
import com.shimeta.storage.ObjectStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 图文知识库 M2b：图片数据集。知识库里直接上传图片（导视图、设备面板、产品图），每张图是一条独立知识。
 * <ul>
 *   <li>每张图建一条「只有一张图」的文档记录（外部文档 ID 以 img- 开头），文档列表、启停、删除沿用文档的机制；</li>
 *   <li>人工写的说明、识别模型读出的图中文字做成派生切片（可交给模型），模型生成的描述做成只用于召回的索引项；</li>
 *   <li>没有识别模型时，只靠人工说明检索；说明为空又没识别结果的图不会被检索到；</li>
 *   <li>识别复用 M2 的后台队列和缓存（同一张图只识别一次），人工改过的描述不会被重新识别覆盖。</li>
 * </ul>
 */
@Service
public class KnowledgeImageItemService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeImageItemService.class);

    static final int MAX_FILES_PER_REQUEST = 20;
    static final long MAX_FILE_BYTES = 10L * 1024 * 1024;
    static final int MAX_CAPTION = 500;
    static final int MAX_DESCRIPTION = 2000;
    private static final Set<String> IMAGE_EXT = Set.of("png", "jpg", "jpeg", "gif", "bmp", "webp");

    private final KnowledgeBaseRepository kbRepository;
    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeFigureRepository figureRepository;
    private final ObjectStorageService storage;
    private final ResourceAuthorizationService authorization;
    private final FigureRecognizers recognizers;
    private final FigureRecognitionQueue queue;
    private final FigureDerivedChunks derived;
    private final FigureUrlSigner signer;
    private final KnowledgeBaseService knowledgeBaseService;
    private final TransactionTemplate tx;
    private final KnowledgeDocumentChunkRepository chunkRepository;

    public KnowledgeImageItemService(KnowledgeBaseRepository kbRepository, KnowledgeDocumentRepository documentRepository,
                                     KnowledgeFigureRepository figureRepository, ObjectStorageService storage,
                                     ResourceAuthorizationService authorization, FigureRecognizers recognizers,
                                     FigureRecognitionQueue queue, FigureDerivedChunks derived, FigureUrlSigner signer,
                                     @Lazy KnowledgeBaseService knowledgeBaseService, TransactionTemplate tx,
                                     KnowledgeDocumentChunkRepository chunkRepository) {
        this.kbRepository = kbRepository;
        this.documentRepository = documentRepository;
        this.figureRepository = figureRepository;
        this.storage = storage;
        this.authorization = authorization;
        this.recognizers = recognizers;
        this.queue = queue;
        this.derived = derived;
        this.signer = signer;
        this.knowledgeBaseService = knowledgeBaseService;
        this.tx = tx;
        this.chunkRepository = chunkRepository;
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

    private KnowledgeFigure requireItem(String kbId, String figureId) {
        return figureRepository.findById(figureId)
                .filter(f -> kbId.equals(f.getKnowledgeBaseId()) && f.standalone())
                .orElseThrow(() -> new IllegalArgumentException("图片不存在"));
    }

    // ==================== 上传 ====================

    /**
     * 批量上传图片。每张图单独处理：不合格的跳过并写进 rejected，不影响其他图。
     *
     * @param captions 和 files 按顺序对应的人工说明，可以比 files 短或为空
     */
    public Map<String, Object> upload(String kbId, List<MultipartFile> files, List<String> captions, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        if (!"SPRING_AI".equalsIgnoreCase(kb.getProvider())) {
            throw new IllegalArgumentException("图片数据集只支持自研知识库");
        }
        if (!kb.textImageMode()) {
            throw new IllegalArgumentException("知识库是纯文字模式，先在「图文设置」里切换到图文关联");
        }
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("请选择要上传的图片");
        }
        if (files.size() > MAX_FILES_PER_REQUEST) {
            throw new IllegalArgumentException("一次最多上传 " + MAX_FILES_PER_REQUEST + " 张图片");
        }
        Set<String> knownSha = new HashSet<>();
        for (KnowledgeFigure f : figureRepository.findByKnowledgeBaseIdAndSourceOrderByCreatedAtDesc(
                kbId, KnowledgeFigure.SOURCE_UPLOAD)) {
            knownSha.add(f.getSha256());
        }
        boolean canRecognize = recognizers.plan(kb).available();
        List<Map<String, Object>> created = new ArrayList<>();
        List<Map<String, Object>> rejected = new ArrayList<>();
        List<String> toRecognize = new ArrayList<>();
        for (int i = 0; i < files.size(); i++) {
            MultipartFile file = files.get(i);
            String name = displayName(file.getOriginalFilename());
            String caption = captions != null && i < captions.size() ? cleanCaption(captions.get(i)) : null;
            try {
                String problem = check(file);
                if (problem != null) {
                    rejected.add(reject(name, problem));
                    continue;
                }
                FigureExtractor.ExtractedFigure img = FigureExtractor.normalizeUpload(file.getBytes());
                if (img == null) {
                    rejected.add(reject(name, "图片无法读取，或宽高小于 " + 24 + " 像素"));
                    continue;
                }
                if (!knownSha.add(img.sha256())) {
                    rejected.add(reject(name, "知识库里已经有这张图片"));
                    continue;
                }
                KnowledgeFigure f = save(kb, name, caption, img, canRecognize);
                if (KnowledgeFigure.REC_PENDING.equals(f.getRecognitionStatus())) {
                    toRecognize.add(f.getId());
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", f.getId());
                m.put("name", name);
                created.add(m);
            } catch (Exception e) {
                log.warn("上传图片失败 kb={} file={}: {}", kbId, name, e.getMessage());
                rejected.add(reject(name, "处理失败：" + e.getMessage()));
            }
        }
        queue.enqueue(toRecognize);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", created);
        out.put("rejected", rejected);
        out.put("recognizing", toRecognize.size());
        out.put("recognizerAvailable", canRecognize);
        return out;
    }

    private static Map<String, Object> reject(String name, String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("reason", reason);
        return m;
    }

    private static String check(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return "文件内容为空";
        }
        if (file.getSize() > MAX_FILE_BYTES) {
            return "超过 " + (MAX_FILE_BYTES >> 20) + " MB 限制";
        }
        String ext = extensionOf(file.getOriginalFilename());
        if (!IMAGE_EXT.contains(ext)) {
            return "格式「." + ext + "」不支持，只支持 PNG、JPG、GIF、BMP、WEBP";
        }
        return null;
    }

    private KnowledgeFigure save(KnowledgeBase kb, String name, String caption, FigureExtractor.ExtractedFigure img,
                                 boolean canRecognize) throws IOException {
        String docId = "doc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        String figId = "fig-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        String ext = "image/png".equals(img.mimeType()) ? "png" : "jpg";
        String base = "kb/" + kb.getId() + "/docs/" + docId + "/figures/" + figId;
        String key = base + "." + ext;
        storage.putObject(key, new ByteArrayInputStream(img.bytes()), img.bytes().length, img.mimeType());
        String thumbKey = null;
        byte[] thumb = FigureExtractor.thumbnail(img.bytes(), 360);
        if (thumb != null) {
            thumbKey = base + "_thumb.jpg";
            storage.putObject(thumbKey, new ByteArrayInputStream(thumb), thumb.length, "image/jpeg");
        }
        String thumbKeyFinal = thumbKey;
        KnowledgeFigure saved;
        KnowledgeDocument doc;
        try {
            var result = tx.execute(status -> {
                KnowledgeDocument d = new KnowledgeDocument();
                d.setId(docId);
                d.setKnowledgeBaseId(kb.getId());
                d.setExternalDocId(KnowledgeFigure.IMAGE_ITEM_DOC_PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
                d.setName(name);
                d.setExtension(ext);
                d.setFileSize((long) img.bytes().length);
                d.setIndexingStatus("completed");
                d.setWordCount(caption == null ? 0L : (long) caption.length());
                d.setEnabled(true);
                d.setFileFormat("IMAGE");
                d.setParserType(KnowledgeFigure.IMAGE_ITEM_PARSER);
                d.setIsScanned(false);
                d.setSha256(img.sha256());
                d.setObjectKey(key);
                d = documentRepository.save(d);

                KnowledgeFigure f = new KnowledgeFigure();
                f.setId(figId);
                f.setSource(KnowledgeFigure.SOURCE_UPLOAD);
                f.setKnowledgeBaseId(kb.getId());
                f.setDocumentId(d.getId());
                f.setChunkDocumentId(d.getExternalDocId());
                f.setFigureNo(1);
                f.setObjectKey(key);
                f.setThumbnailKey(thumbKeyFinal);
                f.setSha256(img.sha256());
                f.setMimeType(img.mimeType());
                f.setWidth(img.width());
                f.setHeight(img.height());
                f.setSizeBytes((long) img.bytes().length);
                f.setCaption(caption);
                f.setCaptionEdited(caption != null);
                f.setLinkStatus(KnowledgeFigure.LINK_STANDALONE);
                f.setRecognitionStatus(canRecognize ? KnowledgeFigure.REC_PENDING : KnowledgeFigure.REC_NONE);
                f = figureRepository.save(f);

                // 重新读一次知识库再改计数，不覆盖别人同时改的设置
                kbRepository.findById(kb.getId()).ifPresent(fresh -> {
                    fresh.setDocumentCount((int) documentRepository.countByKnowledgeBaseId(fresh.getId()));
                    kbRepository.save(fresh);
                });
                return new Object[]{f, d};
            });
            saved = (KnowledgeFigure) ((Object[]) result)[0];
            doc = (KnowledgeDocument) ((Object[]) result)[1];
        } catch (RuntimeException e) {
            deleteFiles(key, thumbKey);
            throw e;
        }
        // 有说明就先能被检索到；识别完成后队列会再更新一次
        syncIndex(kb, doc, saved);
        return saved;
    }

    private void deleteFiles(String... keys) {
        for (String k : keys) {
            if (k == null) {
                continue;
            }
            try {
                storage.deleteObject(k);
            } catch (RuntimeException e) {
                log.debug("清理图片文件失败 {}: {}", k, e.getMessage());
            }
        }
    }

    // ==================== 列表、修改、删除 ====================

    /** @param status 空 = 全部；PENDING 识别中、FAILED 识别失败、NO_RESULT 没有可检索内容、DISABLED 已停用 */
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public Map<String, Object> list(String kbId, String keyword, String status, int page, int size, CurrentActor actor) {
        requireView(kbId, actor);
        List<KnowledgeFigure> all = figureRepository.findByKnowledgeBaseIdAndSourceOrderByCreatedAtDesc(
                kbId, KnowledgeFigure.SOURCE_UPLOAD);
        Map<String, KnowledgeDocument> docs = new java.util.HashMap<>();
        for (KnowledgeDocument d : documentRepository.findByKnowledgeBaseId(kbId)) {
            docs.put(d.getId(), d);
        }
        Set<String> indexed = all.isEmpty() ? Set.of()
                : new HashSet<>(chunkRepository.findIndexedFigureIds(all.stream().map(KnowledgeFigure::getId).toList()));
        long pending = 0;
        long failed = 0;
        long noResult = 0;
        long disabled = 0;
        for (KnowledgeFigure f : all) {
            pending += KnowledgeFigure.REC_PENDING.equals(f.getRecognitionStatus()) ? 1 : 0;
            failed += KnowledgeFigure.REC_FAILED.equals(f.getRecognitionStatus()) ? 1 : 0;
            noResult += indexed.contains(f.getId()) || Boolean.FALSE.equals(f.getEnabled()) ? 0 : 1;
            disabled += Boolean.FALSE.equals(f.getEnabled()) ? 1 : 0;
        }
        String kw = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        String st = status == null ? "" : status.strip().toUpperCase(Locale.ROOT);
        List<KnowledgeFigure> filtered = new ArrayList<>();
        for (KnowledgeFigure f : all) {
            KnowledgeDocument d = docs.get(f.getDocumentId());
            if (!kw.isEmpty() && !(contains(d == null ? null : d.getName(), kw) || contains(f.getCaption(), kw)
                    || contains(f.getDescription(), kw) || contains(f.getRecognizedText(), kw))) {
                continue;
            }
            boolean ok = switch (st) {
                case "PENDING" -> KnowledgeFigure.REC_PENDING.equals(f.getRecognitionStatus());
                case "FAILED" -> KnowledgeFigure.REC_FAILED.equals(f.getRecognitionStatus());
                case "NO_RESULT" -> !indexed.contains(f.getId()) && !Boolean.FALSE.equals(f.getEnabled());
                case "DISABLED" -> Boolean.FALSE.equals(f.getEnabled());
                default -> true;
            };
            if (ok) {
                filtered.add(f);
            }
        }
        int sz = Math.max(1, Math.min(size <= 0 ? 24 : size, 100));
        int pg = Math.max(1, page);
        int from = Math.min((pg - 1) * sz, filtered.size());
        int to = Math.min(from + sz, filtered.size());
        List<Map<String, Object>> items = new ArrayList<>();
        for (KnowledgeFigure f : filtered.subList(from, to)) {
            items.add(view(f, docs.get(f.getDocumentId()), indexed.contains(f.getId())));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", filtered.size());
        out.put("page", pg);
        out.put("size", sz);
        out.put("items", items);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", all.size());
        summary.put("pending", pending);
        summary.put("failed", failed);
        summary.put("noResult", noResult);
        summary.put("disabled", disabled);
        out.put("summary", summary);
        return out;
    }

    private static boolean contains(String s, String kwLower) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(kwLower);
    }

    /** 有说明、识别文字或描述，才有可检索的内容 */
    private static boolean hasContent(KnowledgeFigure f) {
        return notBlank(f.getCaption()) || notBlank(f.getRecognizedText()) || notBlank(f.getDescription());
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    /** 重建检索切片，并按结果更新文档记录的分块数（文件文档库列表里显示） */
    private void syncIndex(KnowledgeBase kb, KnowledgeDocument doc, KnowledgeFigure f) {
        boolean ok = derived.sync(kb, doc, f);
        if (doc == null) {
            return;
        }
        tx.executeWithoutResult(s -> documentRepository.findById(doc.getId()).ifPresent(d -> {
            FigureDerivedChunks.updateImageItemCounts(d, f, ok);
            documentRepository.save(d);
        }));
    }

    /** 重建索引时用：按现在的说明和识别结果重新建这张图的检索切片（重新向量化），不重新识别 */
    public void reindex(KnowledgeBase kb, KnowledgeDocument doc) {
        for (KnowledgeFigure f : figureRepository.findByDocumentIdOrderByFigureNoAsc(doc.getId())) {
            if (f.standalone()) {
                syncIndex(kb, doc, f);
            }
        }
    }

    private Map<String, Object> view(KnowledgeFigure f, KnowledgeDocument doc) {
        return view(f, doc, !chunkRepository.findIndexedFigureIds(List.of(f.getId())).isEmpty());
    }

    private Map<String, Object> view(KnowledgeFigure f, KnowledgeDocument doc, boolean indexed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", f.getId());
        m.put("documentId", f.getDocumentId());
        m.put("name", doc == null ? null : doc.getName());
        m.put("caption", f.getCaption());
        m.put("description", f.getDescription());
        m.put("descriptionEdited", Boolean.TRUE.equals(f.getDescriptionEdited()));
        m.put("recognizedText", f.getRecognizedText());
        m.put("recognitionStatus", f.getRecognitionStatus());
        m.put("recognizer", f.getRecognizer());
        m.put("recognizerModel", f.getRecognizerModel());
        m.put("errorMessage", f.getErrorMessage());
        // 真正建好了检索切片才算能被检索到（向量化失败时为 false）；停用的图不算
        m.put("searchable", indexed);
        m.put("hasContent", hasContent(f));
        m.put("enabled", !Boolean.FALSE.equals(f.getEnabled()));
        m.put("width", f.getWidth());
        m.put("height", f.getHeight());
        m.put("sizeBytes", f.getSizeBytes());
        m.put("createdAt", f.getCreatedAt());
        // 开放接口调用时图片地址和凭证绑定，凭证吊销后失效
        var ctx = com.shimeta.security.OpenApiContext.get();
        String keyId = ctx == null || ctx.getKey() == null ? null : ctx.getKey().getId();
        m.put("url", signer.contentUrl(f.getId(), keyId));
        m.put("thumbnailUrl", f.getThumbnailKey() == null ? signer.contentUrl(f.getId(), keyId) : signer.thumbnailUrl(f.getId(), keyId));
        return m;
    }

    /** caption、description、enabled 为空时不改；description 传空字符串表示清空并恢复由模型识别 */
    public record ItemPatch(String caption, String description, Boolean enabled) {
    }

    public Map<String, Object> patch(String kbId, String figureId, ItemPatch req, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        KnowledgeFigure f = requireItem(kbId, figureId);
        if (req.caption() != null) {
            String c = cleanCaption(req.caption());
            f.setCaption(c);
            f.setCaptionEdited(c != null);
        }
        if (req.description() != null) {
            String d = req.description().strip();
            if (d.length() > MAX_DESCRIPTION) {
                d = d.substring(0, MAX_DESCRIPTION);
            }
            f.setDescription(d.isEmpty() ? null : d);
            f.setDescriptionEdited(!d.isEmpty());
        }
        if (req.enabled() != null) {
            f.setEnabled(req.enabled());
        }
        KnowledgeFigure saved = figureRepository.save(f);
        KnowledgeDocument doc = documentRepository.findById(saved.getDocumentId()).orElse(null);
        if (doc != null && req.enabled() != null) {
            doc.setEnabled(req.enabled());
            documentRepository.save(doc);
        }
        syncIndex(kb, doc, saved);
        return view(saved, doc);
    }

    /**
     * 批量修改：enabled 不为空时一起启停；caption 不为空时按 captionMode 改说明：
     * REPLACE 换成这句、PREFIX 加在原说明前面、APPEND 加在后面、CLEAR 清空。先检查全部 ID，一次最多 200 张。
     */
    public record BatchPatch(List<String> ids, Boolean enabled, String caption, String captionMode) {
    }

    public Map<String, Object> batch(String kbId, BatchPatch req, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        if (req == null || req.ids() == null || req.ids().isEmpty()) {
            throw new IllegalArgumentException("请选择图片");
        }
        if (req.ids().size() > 200) {
            throw new IllegalArgumentException("一次最多改 200 张");
        }
        String mode = req.captionMode() == null ? "REPLACE" : req.captionMode().strip().toUpperCase(Locale.ROOT);
        boolean changeCaption = "CLEAR".equals(mode) || req.caption() != null && !req.caption().isBlank();
        if (req.enabled() == null && !changeCaption) {
            throw new IllegalArgumentException("没有要改的内容");
        }
        if (!List.of("REPLACE", "PREFIX", "APPEND", "CLEAR").contains(mode)) {
            throw new IllegalArgumentException("不支持的说明修改方式：" + req.captionMode());
        }
        List<KnowledgeFigure> targets = new ArrayList<>();
        for (String id : new java.util.LinkedHashSet<>(req.ids())) {
            targets.add(requireItem(kbId, id));
        }
        String add = req.caption() == null ? "" : req.caption().strip();
        int changed = 0;
        for (KnowledgeFigure f : targets) {
            if (changeCaption) {
                String old = f.getCaption() == null ? "" : f.getCaption();
                String next = switch (mode) {
                    case "CLEAR" -> null;
                    case "PREFIX" -> old.isEmpty() ? add : add + " " + old;
                    case "APPEND" -> old.isEmpty() ? add : old + " " + add;
                    default -> add;
                };
                String c = cleanCaption(next);
                f.setCaption(c);
                f.setCaptionEdited(c != null);
            }
            if (req.enabled() != null) {
                f.setEnabled(req.enabled());
            }
            KnowledgeFigure saved = figureRepository.save(f);
            KnowledgeDocument doc = documentRepository.findById(saved.getDocumentId()).orElse(null);
            if (doc != null && req.enabled() != null) {
                doc.setEnabled(req.enabled());
                documentRepository.save(doc);
            }
            syncIndex(kb, doc, saved);
            changed++;
        }
        return Map.of("changed", changed);
    }

    /** 删除图片：连同它的文档记录、派生切片、文件一起删。先检查全部 ID，再在一个事务里删，要么全删要么都不删 */
    public Map<String, Object> delete(String kbId, List<String> figureIds, CurrentActor actor) {
        requireManage(kbId, actor);
        if (figureIds == null || figureIds.isEmpty()) {
            throw new IllegalArgumentException("请选择要删除的图片");
        }
        List<String> docIds = new ArrayList<>();
        for (String id : new java.util.LinkedHashSet<>(figureIds)) {
            docIds.add(requireItem(kbId, id).getDocumentId());
        }
        tx.executeWithoutResult(s -> docIds.forEach(docId -> knowledgeBaseService.deleteDocument(kbId, docId, actor)));
        return Map.of("deleted", docIds.size());
    }

    // ==================== 小工具 ====================

    static String cleanCaption(String caption) {
        if (caption == null) {
            return null;
        }
        String c = caption.strip().replaceAll("[\\r\\n]+", " ");
        if (c.isEmpty()) {
            return null;
        }
        return c.length() > MAX_CAPTION ? c.substring(0, MAX_CAPTION) : c;
    }

    static String extensionOf(String filename) {
        if (filename == null || !filename.contains(".")) {
            return "";
        }
        return filename.substring(filename.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }

    /** 只取文件名，去掉目录部分（浏览器有时带路径） */
    static String displayName(String filename) {
        if (filename == null || filename.isBlank()) {
            return "图片";
        }
        String n = filename.replace('\\', '/');
        n = n.substring(n.lastIndexOf('/') + 1).strip();
        if (n.isEmpty()) {
            return "图片";
        }
        return n.length() > 200 ? n.substring(n.length() - 200) : n;
    }
}
