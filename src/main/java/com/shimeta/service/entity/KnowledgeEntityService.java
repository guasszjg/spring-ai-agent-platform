package com.shimeta.service.entity;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeDocumentChunk;
import com.shimeta.model.KnowledgeEntity;
import com.shimeta.rag.SpringAiKnowledgeBaseProvider;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeEntityRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.ResourceAuthorizationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 结构化条目（v2.3.0）：文档入库、重建后在后台解析「【名称】字段：值；…」记录，存成条目；
 * 回答「有哪些」「多少家」时由平台整理名单；回答后核对名称是否在资料里。
 * 不调用模型。人工可以停用条目（重新提取时保留停用）。
 */
@Service
public class KnowledgeEntityService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeEntityService.class);

    /** 名单和核对用的主要字段：名称之外，这些字段参与「主要字段」匹配 */
    static final List<String> PRIMARY_KEYS = List.of("分类", "类别", "类型", "经营品类", "品类", "业态", "位置", "铺位号",
            "楼层", "区域", "品牌英文名", "英文名", "型号", "系列");
    static final List<String> LOCATION_KEYS = List.of("位置", "楼层", "区域", "铺位号");

    private final KnowledgeEntityRepository repository;
    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeDocumentChunkRepository chunkRepository;
    private final KnowledgeBaseRepository kbRepository;
    private final ResourceAuthorizationService authorization;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kb-entity");
        t.setDaemon(true);
        return t;
    });
    /** 知识库 → 条目缓存（检索每次都要用，按条目数和最后修改时间判断是否过期） */
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();

    private record CacheEntry(long version, List<EntityQuery.Candidate> candidates) {
    }

    public KnowledgeEntityService(KnowledgeEntityRepository repository, KnowledgeDocumentRepository documentRepository,
                                  KnowledgeDocumentChunkRepository chunkRepository, KnowledgeBaseRepository kbRepository,
                                  ResourceAuthorizationService authorization, TransactionTemplate tx) {
        this.repository = repository;
        this.documentRepository = documentRepository;
        this.chunkRepository = chunkRepository;
        this.kbRepository = kbRepository;
        this.authorization = authorization;
        this.tx = tx;
    }

    /** 检索按「问名称」调权重时，用条目名称判断问题里有没有店名、品牌（v2.3.0 第三批） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProvider(@org.springframework.context.annotation.Lazy SpringAiKnowledgeBaseProvider provider) {
        if (provider != null) {
            provider.setNameHint(this::mentionsName);
        }
    }

    // ==================== 提取 ====================

    /** 文档的文字：按切片顺序取父块（没有父块的取切片本身），同一个父块只取一次 */
    static String documentText(List<KnowledgeDocumentChunk> chunks) {
        StringBuilder sb = new StringBuilder();
        Set<String> parents = new HashSet<>();
        for (KnowledgeDocumentChunk c : chunks) {
            if (c.getChunkType() != null && !"CHILD".equalsIgnoreCase(c.getChunkType()) && !"PARENT".equalsIgnoreCase(c.getChunkType())) {
                continue;
            }
            if (c.getParentChunkId() != null && c.getParentContent() != null) {
                if (parents.add(c.getParentChunkId())) {
                    sb.append(c.getParentContent()).append('\n');
                }
            } else if (c.getContent() != null) {
                sb.append(c.getContent()).append('\n');
            }
        }
        return sb.toString();
    }

    /** 重新提取一个文档：删掉原来解析出的条目，写入新解析的；人工停用过的同名条目保持停用 */
    public int extractDocument(KnowledgeDocument doc) {
        String chunkDocId = doc.getExternalDocId() != null ? doc.getExternalDocId() : doc.getId();
        List<KnowledgeDocumentChunk> chunks = chunkRepository.findByDocumentIdOrderByChunkIndexAsc(chunkDocId);
        List<EntityParser.Record> records = EntityParser.parse(documentText(chunks));
        Integer n = tx.execute(s -> {
            Set<String> disabled = new HashSet<>();
            for (KnowledgeEntity e : repository.findByDocumentId(doc.getId())) {
                if (KnowledgeEntity.DISABLED.equals(e.getStatus())) {
                    disabled.add(e.getNameKey());
                }
            }
            repository.deleteByDocumentId(doc.getId());
            Map<String, KnowledgeEntity> byKey = new LinkedHashMap<>();
            for (EntityParser.Record r : records) {
                String key = EntityParser.nameKey(r.name());
                if (key.isEmpty() || byKey.containsKey(key)) {
                    continue;
                }
                KnowledgeEntity e = new KnowledgeEntity();
                e.setKnowledgeBaseId(doc.getKnowledgeBaseId());
                e.setDocumentId(doc.getId());
                e.setName(cut(r.name(), 200));
                e.setNameKey(cut(key, 200));
                e.setCategory(r.category() == null ? null : cut(r.category(), 200));
                e.setAttributes(json(r.fields()));
                e.setStatus(disabled.contains(key) ? KnowledgeEntity.DISABLED : KnowledgeEntity.ACTIVE);
                byKey.put(key, e);
            }
            repository.saveAll(byKey.values());
            documentRepository.findById(doc.getId()).ifPresent(d -> {
                d.setEntityScannedAt(LocalDateTime.now());
                documentRepository.save(d);
            });
            return byKey.size();
        });
        cache.remove(doc.getKnowledgeBaseId());
        if (n != null && n > 0) {
            log.info("结构化条目提取 kb={} doc={}：{} 条", doc.getKnowledgeBaseId(), doc.getName(), n);
        }
        return n == null ? 0 : n;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRebuilt(SpringAiKnowledgeBaseProvider.DocumentChunksRebuiltEvent e) {
        documentRepository.findByExternalDocId(e.documentId()).ifPresent(doc -> worker.submit(() -> safeExtract(doc)));
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onRemoved(SpringAiKnowledgeBaseProvider.DocumentRemovedEvent e) {
        worker.submit(() -> {
            try {
                documentRepository.findByExternalDocId(e.documentId()).ifPresentOrElse(
                        doc -> tx.executeWithoutResult(s -> repository.deleteByDocumentId(doc.getId())),
                        () -> tx.executeWithoutResult(s -> repository.deleteByDocumentId(e.documentId())));
            } catch (RuntimeException ex) {
                log.warn("删除结构化条目失败 doc={}: {}", e.documentId(), ex.getMessage());
            }
            cache.remove(e.knowledgeBaseId());
        });
    }

    private void safeExtract(KnowledgeDocument doc) {
        try {
            extractDocument(doc);
        } catch (RuntimeException ex) {
            log.warn("提取结构化条目失败 doc={}: {}", doc.getId(), ex.getMessage());
        }
    }

    /** 启动后和每 3 分钟：给已入库、还没提取过的文档补提取（新上传的文档、升级前的老文档） */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        worker.submit(this::sweep);
    }

    @Scheduled(initialDelay = 180_000, fixedDelay = 180_000)
    public void scheduledSweep() {
        worker.submit(this::sweep);
    }

    void sweep() {
        try {
            for (KnowledgeDocument doc : documentRepository.findByEntityScannedAtIsNullAndIndexingStatus("completed")) {
                if (com.shimeta.model.KnowledgeFigure.isImageItemDoc(doc.getExternalDocId())) {
                    continue;
                }
                KnowledgeBase kb = kbRepository.findById(doc.getKnowledgeBaseId()).orElse(null);
                if (kb == null || !"SPRING_AI".equalsIgnoreCase(kb.getProvider())) {
                    continue;
                }
                safeExtract(doc);
            }
        } catch (RuntimeException e) {
            log.warn("结构化条目补提取失败: {}", e.getMessage());
        }
    }

    /** 手动重新提取整个知识库（后台进行） */
    public Map<String, Object> reextract(String kbId, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        List<KnowledgeDocument> docs = documentRepository.findByKnowledgeBaseId(kb.getId());
        worker.submit(() -> {
            for (KnowledgeDocument d : docs) {
                if (!com.shimeta.model.KnowledgeFigure.isImageItemDoc(d.getExternalDocId())) {
                    safeExtract(d);
                }
            }
        });
        return Map.of("documents", docs.size());
    }

    // ==================== 管理 ====================

    public Map<String, Object> list(String kbId, String keyword, String status, int page, int size, CurrentActor actor) {
        KnowledgeBase kb = requireView(kbId, actor);
        String kw = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        Map<String, String> docNames = new HashMap<>();
        for (KnowledgeDocument d : documentRepository.findByKnowledgeBaseId(kb.getId())) {
            docNames.put(d.getId(), d.getName());
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Long> categories = new LinkedHashMap<>();
        long active = 0;
        for (KnowledgeEntity e : repository.findByKnowledgeBaseIdOrderByNameAsc(kb.getId())) {
            Map<String, String> attrs = attrs(e);
            if (KnowledgeEntity.ACTIVE.equals(e.getStatus())) {
                active++;
            }
            if (e.getCategory() != null) {
                categories.merge(e.getCategory(), 1L, Long::sum);
            }
            if (status != null && !status.isBlank() && !status.equalsIgnoreCase(e.getStatus())) {
                continue;
            }
            if (!kw.isEmpty() && !(e.getName() + " " + e.getCategory() + " " + attrs.values()).toLowerCase(Locale.ROOT).contains(kw)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", e.getId());
            row.put("name", e.getName());
            row.put("category", e.getCategory());
            row.put("location", location(attrs));
            row.put("attributes", attrs);
            row.put("status", e.getStatus());
            row.put("documentName", docNames.get(e.getDocumentId()));
            rows.add(row);
        }
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(100, size));
        int from = Math.min(rows.size(), (p - 1) * s);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", rows.size());
        out.put("page", p);
        out.put("size", s);
        out.put("items", rows.subList(from, Math.min(rows.size(), from + s)));
        out.put("activeCount", active);
        out.put("allCount", repository.countByKnowledgeBaseId(kb.getId()));
        out.put("categories", categories);
        out.put("entityAnswer", !Boolean.FALSE.equals(kb.getEntityAnswer()));
        out.put("pendingDocuments", documentRepository.findByKnowledgeBaseId(kb.getId()).stream()
                .filter(d -> d.getEntityScannedAt() == null && "completed".equals(d.getIndexingStatus())).count());
        return out;
    }

    public Map<String, Object> setStatus(String kbId, List<String> ids, boolean enabled, CurrentActor actor) {
        requireManage(kbId, actor);
        int n = 0;
        for (KnowledgeEntity e : repository.findAllById(ids == null ? List.of() : ids)) {
            if (!kbId.equals(e.getKnowledgeBaseId())) {
                continue;
            }
            e.setStatus(enabled ? KnowledgeEntity.ACTIVE : KnowledgeEntity.DISABLED);
            repository.save(e);
            n++;
        }
        cache.remove(kbId);
        return Map.of("updated", n);
    }

    public Map<String, Object> setEntityAnswer(String kbId, boolean enabled, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        kb.setEntityAnswer(enabled);
        kbRepository.save(kb);
        return Map.of("entityAnswer", enabled);
    }

    /** 试一试：一个问题会不会按名单回答、名单是什么（不看「参与回答」开关） */
    public Map<String, Object> preview(String kbId, String query, CurrentActor actor) {
        requireView(kbId, actor);
        Map<String, Object> out = new LinkedHashMap<>();
        EntityQuery.Intent intent = EntityQuery.intent(query);
        out.put("intent", intent == null ? null : intent.name());
        out.put("terms", EntityQuery.terms(query));
        EntityQuery.Result r = EntityQuery.match(query, candidates(kbId));
        out.put("matched", r != null);
        if (r != null) {
            out.put("usedTerms", r.terms());
            out.put("secondary", r.secondary());
            out.put("count", r.matches().size());
            out.put("items", r.matches().stream().map(c -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", c.name());
                m.put("location", c.location());
                return m;
            }).toList());
            out.put("block", EntityQuery.block(r));
        } else {
            out.put("reason", intent == null ? "不是「有哪些」「多少家」这类问题，照常检索回答"
                    : "没有筛出条目（问题里没有条件词，或条件在条目里找不到），照常检索回答");
        }
        return out;
    }

    // ==================== 回答用 ====================

    /** 一次回答的名单：拼进提示词的文字、筛选结果；以及知识库全部条目名称（答案核对用） */
    public record Answer(String block, EntityQuery.Result result, List<String> knownNames) {
        public List<String> listedNames() {
            return result == null ? List.of() : result.matches().stream().map(EntityQuery.Candidate::name).toList();
        }
    }

    /**
     * 枚举、统计问题：在开了「结构化条目参与回答」的知识库里筛选；不是这类问题、没筛出来时 block 为空，
     * knownNames 仍返回（用于核对回答里有没有资料外的名称）。没有任何条目时返回 null。
     */
    public Answer answer(Collection<String> kbIds, String query) {
        List<EntityQuery.Candidate> all = new ArrayList<>();
        for (String kbId : new java.util.LinkedHashSet<>(kbIds == null ? List.<String>of() : kbIds)) {
            KnowledgeBase kb = kbId == null ? null : kbRepository.findById(kbId).orElse(null);
            if (kb == null || Boolean.FALSE.equals(kb.getEntityAnswer()) || Boolean.FALSE.equals(kb.getEnabled())) {
                continue;
            }
            all.addAll(candidates(kbId));
        }
        if (all.isEmpty()) {
            return null;
        }
        List<String> known = all.stream().map(EntityQuery.Candidate::name).distinct().toList();
        EntityQuery.Result r = EntityQuery.match(query, all);
        return new Answer(r == null ? null : EntityQuery.block(r), r, known);
    }

    /** 问题里是否出现了某个条目名称（检索时按「问名称」调权重用） */
    public boolean mentionsName(String kbId, String query) {
        if (kbId == null || query == null || query.isBlank()) {
            return false;
        }
        String q = EntityParser.nameKey(query);
        for (EntityQuery.Candidate c : candidates(kbId)) {
            String k = EntityParser.nameKey(c.name());
            if (k.length() >= 2 && q.contains(k)) {
                return true;
            }
        }
        return false;
    }

    List<EntityQuery.Candidate> candidates(String kbId) {
        long version = version(kbId);
        CacheEntry c = cache.get(kbId);
        if (c != null && c.version() == version) {
            return c.candidates();
        }
        List<EntityQuery.Candidate> list = new ArrayList<>();
        for (KnowledgeEntity e : repository.findByKnowledgeBaseIdOrderByNameAsc(kbId)) {
            if (!KnowledgeEntity.ACTIVE.equals(e.getStatus())) {
                continue;
            }
            list.add(candidate(e, attrs(e)));
        }
        cache.put(kbId, new CacheEntry(version, list));
        return list;
    }

    static EntityQuery.Candidate candidate(KnowledgeEntity e, Map<String, String> attrs) {
        StringBuilder primary = new StringBuilder(e.getName()).append(' ');
        if (e.getCategory() != null) {
            primary.append(e.getCategory()).append(' ');
        }
        for (String k : PRIMARY_KEYS) {
            if (attrs.containsKey(k)) {
                primary.append(attrs.get(k)).append(' ');
            }
        }
        StringBuilder full = new StringBuilder(primary);
        attrs.values().forEach(v -> full.append(v).append(' '));
        return new EntityQuery.Candidate(e.getId(), e.getKnowledgeBaseId(), e.getName(), location(attrs),
                primary.toString().toLowerCase(Locale.ROOT), full.toString().toLowerCase(Locale.ROOT));
    }

    static String location(Map<String, String> attrs) {
        List<String> parts = new ArrayList<>();
        for (String k : LOCATION_KEYS) {
            String v = attrs.get(k);
            if (v != null && !v.isBlank() && parts.stream().noneMatch(p -> p.contains(v))) {
                parts.add(v.strip());
            }
        }
        return parts.isEmpty() ? null : String.join(" ", parts);
    }

    private long version(String kbId) {
        // 条目变化（提取、停用）都会清缓存；这里再按条数兜底
        return repository.countByKnowledgeBaseId(kbId);
    }

    Map<String, String> attrs(KnowledgeEntity e) {
        if (e.getAttributes() == null || e.getAttributes().isBlank()) {
            return Map.of();
        }
        try {
            return mapper.readValue(e.getAttributes(), new TypeReference<LinkedHashMap<String, String>>() {
            });
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private String json(Map<String, String> fields) {
        try {
            return mapper.writeValueAsString(fields);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private KnowledgeBase requireView(String kbId, CurrentActor actor) {
        KnowledgeBase kb = kbRepository.findById(kbId).orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        if (actor == null || !authorization.canViewKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权查看该知识库");
        }
        return kb;
    }

    private KnowledgeBase requireManage(String kbId, CurrentActor actor) {
        KnowledgeBase kb = kbRepository.findById(kbId).orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        if (actor == null || !authorization.canManageKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权管理该知识库");
        }
        return kb;
    }

    /** 删除知识库时清掉条目 */
    public void deleteByKnowledgeBase(String kbId) {
        repository.deleteByKnowledgeBaseId(kbId);
        cache.remove(kbId);
    }
}
