package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.PageResult;
import com.shimeta.rag.SpringAiKnowledgeBaseProvider;
import com.shimeta.rag.cache.SemanticCacheService;
import com.shimeta.rag.pipeline.ChunkSettings;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.storage.ObjectStorageService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 文档详情页：文档元数据、切片浏览与搜索、单个切片启停、导出切片、按新的分块设置重新解析。
 * 切片表里的 documentId 是文档的 externalDocId（通用知识库由平台生成）
 */
@Service
public class KnowledgeDocumentDetailService {

    static final int MAX_PAGE_SIZE = 100;

    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeDocumentChunkRepository chunkRepository;
    private final ResourceAuthorizationService authorizationService;
    private final ObjectStorageService objectStorageService;
    private final SpringAiKnowledgeBaseProvider springAiProvider;
    private SemanticCacheService semanticCacheService;

    public KnowledgeDocumentDetailService(KnowledgeBaseRepository knowledgeBaseRepository,
                                          KnowledgeDocumentRepository documentRepository,
                                          KnowledgeDocumentChunkRepository chunkRepository,
                                          ResourceAuthorizationService authorizationService,
                                          @Autowired(required = false) ObjectStorageService objectStorageService,
                                          @Autowired(required = false) SpringAiKnowledgeBaseProvider springAiProvider) {
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.documentRepository = documentRepository;
        this.chunkRepository = chunkRepository;
        this.authorizationService = authorizationService;
        this.objectStorageService = objectStorageService;
        this.springAiProvider = springAiProvider;
    }

    @Autowired(required = false)
    public void setSemanticCacheService(SemanticCacheService semanticCacheService) {
        this.semanticCacheService = semanticCacheService;
    }

    /** 文档列表补上每个文档的切片数 */
    public void fillChunkCounts(Collection<KnowledgeDocument> docs) {
        if (docs == null || docs.isEmpty()) {
            return;
        }
        List<String> ids = docs.stream().map(KnowledgeDocument::getExternalDocId).filter(id -> id != null && !id.isBlank()).toList();
        if (ids.isEmpty()) {
            return;
        }
        Map<String, KnowledgeDocumentChunkRepository.DocumentChunkCount> counts = new LinkedHashMap<>();
        for (var c : chunkRepository.countByDocumentIds(ids)) {
            counts.put(c.getDocumentId(), c);
        }
        for (KnowledgeDocument doc : docs) {
            var c = doc.getExternalDocId() == null ? null : counts.get(doc.getExternalDocId());
            doc.setChunkCount(c == null ? 0L : c.getTotal());
            doc.setEnabledChunkCount(c == null ? 0L : c.getEnabledTotal());
        }
    }

    @Transactional(readOnly = true)
    public Map<String, Object> detail(String kbId, String docId, CurrentActor actor) {
        KnowledgeBase kb = viewable(kbId, actor);
        KnowledgeDocument doc = document(kb, docId);
        var rows = rows(doc);
        long enabled = rows.stream().filter(r -> !Boolean.FALSE.equals(r.getEnabled())).count();
        long parents = rows.stream().map(KnowledgeDocumentChunkRepository.ChunkRow::getParentChunkId)
                .filter(p -> p != null).distinct().count();
        long chars = rows.stream().mapToLong(r -> r.getContent() == null ? 0 : r.getContent().length()).sum();
        int maxChars = rows.stream().mapToInt(r -> r.getContent() == null ? 0 : r.getContent().length()).max().orElse(0);
        ChunkSettings settings = doc.getChunkSettings() == null ? ChunkSettings.defaults() : ChunkSettings.stored(doc.getChunkSettings());

        Map<String, Object> v = new LinkedHashMap<>();
        v.put("document", doc);
        v.put("knowledgeBaseName", kb.getName());
        v.put("provider", kb.getProvider());
        v.put("canManage", authorizationService.canManageKnowledgeBase(actor, kb));
        v.put("chunkCount", rows.size());
        v.put("enabledChunkCount", enabled);
        v.put("parentCount", parents);
        v.put("chunkChars", chars);
        v.put("avgChunkChars", rows.isEmpty() ? 0 : Math.round((double) chars / rows.size()));
        v.put("maxChunkChars", maxChars);
        v.put("chunkSettings", settings);
        v.put("customChunking", doc.getChunkSettings() != null && settings.customChunking());
        v.put("originalAvailable", originalAvailable(doc));
        return v;
    }

    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> chunks(String kbId, String docId, String keyword, String status,
                                                  int page, int size, CurrentActor actor) {
        KnowledgeBase kb = viewable(kbId, actor);
        KnowledgeDocument doc = document(kb, docId);
        var rows = rows(doc);
        Map<String, Integer> parentNo = new LinkedHashMap<>();
        for (var r : rows) {
            if (r.getParentChunkId() != null) {
                parentNo.putIfAbsent(r.getParentChunkId(), parentNo.size() + 1);
            }
        }
        List<String> terms = terms(keyword);
        List<Map<String, Object>> hits = new ArrayList<>();
        for (var r : rows) {
            boolean on = !Boolean.FALSE.equals(r.getEnabled());
            if ("enabled".equals(status) && !on || "disabled".equals(status) && on) {
                continue;
            }
            if (!terms.isEmpty()) {
                String text = ((r.getContextTitle() == null ? "" : r.getContextTitle()) + "\n"
                        + (r.getContent() == null ? "" : r.getContent())).toLowerCase(Locale.ROOT);
                if (terms.stream().anyMatch(t -> !text.contains(t))) {
                    continue;
                }
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", r.getId());
            item.put("index", (r.getChunkIndex() == null ? 0 : r.getChunkIndex()) + 1);
            item.put("contextTitle", r.getContextTitle());
            item.put("content", r.getContent());
            item.put("charCount", r.getContent() == null ? 0 : r.getContent().length());
            item.put("chunkType", r.getChunkType());
            item.put("parentNo", r.getParentChunkId() == null ? null : parentNo.get(r.getParentChunkId()));
            item.put("parentCharCount", r.getParentChunkId() == null ? null : r.getParentLength());
            item.put("enabled", on);
            hits.add(item);
        }
        int safeSize = Math.max(1, Math.min(MAX_PAGE_SIZE, size));
        int safePage = Math.max(1, page);
        int from = Math.min(hits.size(), (safePage - 1) * safeSize);
        int to = Math.min(hits.size(), from + safeSize);
        return new PageResult<>(new ArrayList<>(hits.subList(from, to)), hits.size(), safePage, safeSize);
    }

    /** 停用的切片不参与检索；重新解析或重建索引后切片重新生成，启停状态不保留 */
    @Transactional
    public void setChunkEnabled(String kbId, String docId, String chunkId, boolean enabled, CurrentActor actor) {
        KnowledgeBase kb = manageable(kbId, actor);
        KnowledgeDocument doc = document(kb, docId);
        if (chunkRepository.updateEnabledById(chunkId, doc.getExternalDocId(), enabled) == 0) {
            throw new IllegalArgumentException("切片不存在");
        }
        // 这个分块的补充索引项跟着启停
        chunkRepository.updateEnabledByIndexSourceId(chunkId, enabled);
        clearCache(kb);
    }

    /** 导出全部切片为 CSV（带 BOM，Excel 可直接打开） */
    @Transactional(readOnly = true)
    public byte[] exportCsv(String kbId, String docId, CurrentActor actor) {
        KnowledgeBase kb = viewable(kbId, actor);
        KnowledgeDocument doc = document(kb, docId);
        var rows = rows(doc);
        Map<String, Integer> parentNo = new LinkedHashMap<>();
        StringBuilder sb = new StringBuilder("\uFEFF序号,上下文标题,内容,字数,父块,状态\n");
        for (var r : rows) {
            Integer p = null;
            if (r.getParentChunkId() != null) {
                parentNo.putIfAbsent(r.getParentChunkId(), parentNo.size() + 1);
                p = parentNo.get(r.getParentChunkId());
            }
            sb.append((r.getChunkIndex() == null ? 0 : r.getChunkIndex()) + 1).append(',')
                    .append(csv(r.getContextTitle())).append(',')
                    .append(csv(r.getContent())).append(',')
                    .append(r.getContent() == null ? 0 : r.getContent().length()).append(',')
                    .append(p == null ? "" : p).append(',')
                    .append(Boolean.FALSE.equals(r.getEnabled()) ? "停用" : "启用").append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 用保存的原件按新的分块设置重新解析、向量化，替换这个文档的切片 */
    @Transactional
    public Map<String, Object> reparse(String kbId, String docId, String chunkSettingsJson, CurrentActor actor) {
        KnowledgeBase kb = manageable(kbId, actor);
        if (!"SPRING_AI".equalsIgnoreCase(kb.getProvider()) || springAiProvider == null) {
            throw new IllegalArgumentException("Dify 知识库由 Dify 分块，不支持重新解析");
        }
        KnowledgeDocument doc = document(kb, docId);
        if (com.shimeta.model.KnowledgeFigure.isImageItemDoc(doc.getExternalDocId())) {
            throw new IllegalArgumentException("这是图片库里的图片，请到「图片库」里修改说明或重新识别");
        }
        if (!originalAvailable(doc)) {
            throw new IllegalArgumentException("找不到上传时保存的原件，无法重新解析，请删除后重新上传");
        }
        ChunkSettings settings = ChunkSettings.parse(chunkSettingsJson);
        byte[] bytes;
        try (InputStream in = objectStorageService.getObject(doc.getObjectKey())) {
            bytes = in.readAllBytes();
        } catch (Exception e) {
            throw new IllegalArgumentException("读取原件失败: " + e.getMessage());
        }
        int count = springAiProvider.rebuildDocument(kb.getExternalDatasetId(), doc.getExternalDocId(), doc.getName(),
                bytes, null, settings);
        doc.setChunkSettings(settings != null ? settings.toJson() : null);
        doc.setIndexingStatus("completed");
        doc.setErrorMessage(null);
        documentRepository.save(doc);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("chunkCount", count);
        v.put("customChunking", settings != null && settings.customChunking());
        return v;
    }

    // ==================== 内部 ====================

    private List<KnowledgeDocumentChunkRepository.ChunkRow> rows(KnowledgeDocument doc) {
        if (doc.getExternalDocId() == null || doc.getExternalDocId().isBlank()) {
            return List.of();
        }
        return chunkRepository.findRowsByDocumentId(doc.getExternalDocId());
    }

    private boolean originalAvailable(KnowledgeDocument doc) {
        try {
            return objectStorageService != null && doc.getObjectKey() != null && !doc.getObjectKey().isBlank()
                    && objectStorageService.exists(doc.getObjectKey());
        } catch (Exception e) {
            return false;
        }
    }

    private void clearCache(KnowledgeBase kb) {
        if (semanticCacheService != null) {
            try {
                semanticCacheService.clearCache(kb.getId());
            } catch (Exception ignored) {
                // 缓存清理失败不影响启停
            }
        }
    }

    private KnowledgeBase viewable(String kbId, CurrentActor actor) {
        KnowledgeBase kb = knowledgeBaseRepository.findById(kbId)
                .orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        if (actor == null || !authorizationService.canViewKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权查看该知识库文档");
        }
        return kb;
    }

    private KnowledgeBase manageable(String kbId, CurrentActor actor) {
        KnowledgeBase kb = knowledgeBaseRepository.findById(kbId)
                .orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        if (actor == null || !authorizationService.canManageKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权修改该知识库文档");
        }
        return kb;
    }

    private KnowledgeDocument document(KnowledgeBase kb, String docId) {
        KnowledgeDocument doc = documentRepository.findById(docId)
                .orElseThrow(() -> new IllegalArgumentException("文档不存在: " + docId));
        if (!kb.getId().equals(doc.getKnowledgeBaseId())) {
            throw new IllegalArgumentException("文档不属于该知识库");
        }
        return doc;
    }

    static List<String> terms(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String t : keyword.strip().toLowerCase(Locale.ROOT).split("\\s+")) {
            if (!t.isBlank()) {
                out.add(t);
            }
        }
        return out;
    }

    static String csv(String value) {
        if (value == null) {
            return "";
        }
        String v = value;
        // 防止 Excel 把以 = + - @ 开头的内容当公式执行
        if (!v.isEmpty() && "=+-@".indexOf(v.charAt(0)) >= 0) {
            v = "'" + v;
        }
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }
}
