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
            provider.setAliasExpander(this::standardNames);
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
        List<String> aliasKeys = aliasKeys(doc.getKnowledgeBaseId());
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
                String uniq = key + "|" + java.util.Objects.toString(location(r.fields()), "");
                if (key.isEmpty() || byKey.containsKey(uniq)) {
                    continue;
                }
                KnowledgeEntity e = new KnowledgeEntity();
                e.setKnowledgeBaseId(doc.getKnowledgeBaseId());
                e.setDocumentId(doc.getId());
                e.setName(cut(r.name(), 200));
                e.setNameKey(cut(key, 200));
                e.setCategory(r.category() == null ? null : cut(r.category(), 200));
                e.setAttributes(json(r.fields()));
                e.setAliases(jsonList(EntityAliases.extract(r.name(), r.fields(), aliasKeys)));
                e.setStatus(disabled.contains(key) ? KnowledgeEntity.DISABLED : KnowledgeEntity.ACTIVE);
                byKey.put(uniq, e);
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

    /** 上传入库后马上提取，不等定时补提取；在事务里时等提交后再做 */
    public void extractLater(String documentId) {
        Runnable job = () -> worker.submit(() -> documentRepository.findById(documentId).ifPresent(this::safeExtract));
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            job.run();
                        }
                    });
        } else {
            job.run();
        }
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
            backfillAliases(repository.findByAliasesIsNull());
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

    // ==================== 别名（v4.0） ====================

    private List<String> aliasKeys(String kbId) {
        return EntityAliases.keys(kbRepository.findById(kbId).map(KnowledgeBase::getEntityAliasKeys).orElse(null));
    }

    /** 按条目已有的字段算别名，不用重新解析文档 */
    private void backfillAliases(List<KnowledgeEntity> entities) {
        if (entities == null || entities.isEmpty()) {
            return;
        }
        Map<String, List<String>> keys = new HashMap<>();
        for (KnowledgeEntity e : entities) {
            e.setAliases(jsonList(EntityAliases.extract(e.getName(), attrs(e),
                    keys.computeIfAbsent(e.getKnowledgeBaseId(), this::aliasKeys))));
        }
        repository.saveAll(entities);
        entities.stream().map(KnowledgeEntity::getKnowledgeBaseId).distinct().forEach(cache::remove);
    }

    /** 改别名字段词、错别字候选开关 */
    public Map<String, Object> setAliasSettings(String kbId, String keys, Boolean typoSuggest, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        if (keys != null) {
            String joined = String.join(",", EntityAliases.keys(keys));
            if (joined.length() > 300) {
                throw new IllegalArgumentException("别名字段词太长，最多 300 个字");
            }
            kb.setEntityAliasKeys(joined.equals(EntityAliases.DEFAULT_KEYS) ? null : joined);
        }
        if (typoSuggest != null) {
            kb.setEntityTypoSuggest(typoSuggest);
        }
        kbRepository.save(kb);
        if (keys != null) {
            backfillAliases(repository.findByKnowledgeBaseIdOrderByNameAsc(kbId));
        }
        return Map.of("aliasKeys", String.join(",", EntityAliases.keys(kb.getEntityAliasKeys())),
                "typoSuggest", Boolean.TRUE.equals(kb.getEntityTypoSuggest()));
    }

    /** 问题里用别名叫到的条目，返回标准名（检索时一起查） */
    public List<String> standardNames(String kbId, String query) {
        if (kbId == null || query == null || query.isBlank()) {
            return List.of();
        }
        return candidates(kbId).stream()
                .filter(c -> !EntityAliases.mentions(query, c.name())
                        && c.aliases().stream().anyMatch(a -> EntityAliases.mentions(query, a)))
                .map(EntityQuery.Candidate::name).distinct().limit(3).toList();
    }

    /** 开了错别字候选的知识库里，问题可能写错一个字时给模型的提示；没有返回 null */
    public String typoHint(Collection<String> kbIds, String query) {
        Map<String, String> names = new LinkedHashMap<>();
        for (String kbId : new java.util.LinkedHashSet<>(kbIds == null ? List.<String>of() : kbIds)) {
            KnowledgeBase kb = kbId == null ? null : kbRepository.findById(kbId).orElse(null);
            if (kb == null || !Boolean.TRUE.equals(kb.getEntityTypoSuggest()) || Boolean.FALSE.equals(kb.getEnabled())) {
                continue;
            }
            for (EntityQuery.Candidate c : candidates(kbId)) {
                names.putIfAbsent(c.name(), c.name());
                c.aliases().forEach(a -> names.putIfAbsent(a, c.name()));
            }
        }
        List<EntityAliases.Typo> typos = EntityAliases.typos(query, names, 2);
        if (typos.isEmpty()) {
            return null;
        }
        return "【可能的笔误】" + typos.stream().map(t -> "问题里的「" + t.written() + "」可能是指「" + t.name() + "」")
                .collect(java.util.stream.Collectors.joining("；"))
                + "。先问用户「您是问" + typos.get(0).name() + "吗？」，不要直接当成就是它来回答。";
    }

    // ==================== 管理 ====================

    private com.shimeta.repository.KnowledgeEntityDecisionRepository decisionRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDecisionRepository(com.shimeta.repository.KnowledgeEntityDecisionRepository decisionRepository) {
        this.decisionRepository = decisionRepository;
    }

    /** 条目键：名称 + 位置，人工决定按它对应（重新提取后条目 ID 会变，键不变） */
    static String entityKey(String name, String location) {
        return EntityParser.nameKey(name) + "|" + (location == null ? "" : location.toLowerCase(Locale.ROOT).replaceAll("\\s", ""));
    }

    static Set<String> splitTags(String s) {
        Set<String> out = new java.util.LinkedHashSet<>();
        if (s != null) {
            for (String t : s.split("[,，、]")) {
                if (!t.isBlank()) {
                    out.add(t.strip());
                }
            }
        }
        return out;
    }

    private Map<String, com.shimeta.model.KnowledgeEntityDecision> decisions(String kbId) {
        Map<String, com.shimeta.model.KnowledgeEntityDecision> out = new HashMap<>();
        if (decisionRepository != null) {
            for (var d : decisionRepository.findByKnowledgeBaseId(kbId)) {
                out.put(d.getEntityKey(), d);
            }
        }
        return out;
    }

    public Map<String, Object> list(String kbId, String keyword, String status, int page, int size, CurrentActor actor) {
        return list(kbId, keyword, status, null, page, size, actor);
    }

    /** @param quality 为空不筛；TEMPLATE 只看有「多家相同描述」的；DECIDED 只看人工处理过的 */
    public Map<String, Object> list(String kbId, String keyword, String status, String quality, int page, int size, CurrentActor actor) {
        KnowledgeBase kb = requireView(kbId, actor);
        String kw = keyword == null ? "" : keyword.strip().toLowerCase(Locale.ROOT);
        Map<String, String> docNames = new HashMap<>();
        for (KnowledgeDocument d : documentRepository.findByKnowledgeBaseId(kb.getId())) {
            docNames.put(d.getId(), d.getName());
        }
        Map<String, com.shimeta.model.KnowledgeEntityDecision> decisions = decisions(kb.getId());
        List<KnowledgeEntity> entities = repository.findByKnowledgeBaseIdOrderByNameAsc(kb.getId());
        Map<String, Map<String, Integer>> templates = templateFields(entities);
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Long> categories = new LinkedHashMap<>();
        long active = 0;
        long templated = 0;
        for (KnowledgeEntity e : entities) {
            Map<String, String> attrs = attrs(e);
            String loc = location(attrs);
            var d = decisions.get(entityKey(e.getName(), loc));
            Map<String, Integer> tpl = templates.getOrDefault(e.getId(), Map.of());
            if (KnowledgeEntity.ACTIVE.equals(e.getStatus())) {
                active++;
            }
            if (!tpl.isEmpty()) {
                templated++;
            }
            if (e.getCategory() != null) {
                categories.merge(e.getCategory(), 1L, Long::sum);
            }
            if (status != null && !status.isBlank() && !status.equalsIgnoreCase(e.getStatus())) {
                continue;
            }
            if ("TEMPLATE".equalsIgnoreCase(quality) && tpl.isEmpty() || "DECIDED".equalsIgnoreCase(quality) && d == null) {
                continue;
            }
            String text = (e.getName() + " " + e.getAliases() + " " + e.getCategory() + " " + attrs.values() + " "
                    + (d == null ? "" : d.getTags() + " " + d.getExcludedTags())).toLowerCase(Locale.ROOT);
            if (!kw.isEmpty() && !text.contains(kw)) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", e.getId());
            row.put("name", e.getName());
            row.put("aliases", list(e.getAliases()));
            row.put("category", e.getCategory());
            row.put("location", loc);
            row.put("attributes", attrs);
            row.put("status", e.getStatus());
            row.put("documentName", docNames.get(e.getDocumentId()));
            row.put("tags", d == null ? List.of() : new ArrayList<>(splitTags(d.getTags())));
            row.put("excludedTags", d == null ? List.of() : new ArrayList<>(splitTags(d.getExcludedTags())));
            row.put("decidedBy", d == null ? null : d.getDecidedBy());
            row.put("decidedAt", d == null || d.getDecidedAt() == null ? null : d.getDecidedAt().toString());
            row.put("templateFields", tpl);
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
        out.put("allCount", entities.size());
        out.put("templatedCount", templated);
        out.put("decidedCount", decisions.size());
        out.put("categories", categories);
        out.put("entityAnswer", !Boolean.FALSE.equals(kb.getEntityAnswer()));
        out.put("aliasKeys", String.join(",", EntityAliases.keys(kb.getEntityAliasKeys())));
        out.put("typoSuggest", Boolean.TRUE.equals(kb.getEntityTypoSuggest()));
        out.put("pendingDocuments", documentRepository.findByKnowledgeBaseId(kb.getId()).stream()
                .filter(x -> x.getEntityScannedAt() == null && "completed".equals(x.getIndexingStatus())).count());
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

    /**
     * 人工确认 / 排除标签（「这家是火锅」「这家不是火锅」）。action：CONFIRM 加确认标签、EXCLUDE 加排除标签、
     * CLEAR 撤销这个标签（确认和排除都去掉）。按「名称 + 位置」保存，重新提取后保留；同一标签确认和排除互斥。
     */
    public Map<String, Object> decide(String kbId, List<String> ids, String tag, String action, CurrentActor actor) {
        requireManage(kbId, actor);
        if (decisionRepository == null) {
            throw new IllegalStateException("人工审核不可用");
        }
        String t = tag == null ? "" : tag.strip();
        if (t.isEmpty() || t.length() > 30 || t.matches(".*[,，、].*")) {
            throw new IllegalArgumentException("标签要填 1～30 个字，不能有逗号");
        }
        String act = action == null ? "" : action.strip().toUpperCase(Locale.ROOT);
        if (!Set.of("CONFIRM", "EXCLUDE", "CLEAR").contains(act)) {
            throw new IllegalArgumentException("不认识的操作：" + action);
        }
        int n = 0;
        for (KnowledgeEntity e : repository.findAllById(ids == null ? List.of() : ids)) {
            if (!kbId.equals(e.getKnowledgeBaseId())) {
                continue;
            }
            String key = entityKey(e.getName(), location(attrs(e)));
            var d = decisionRepository.findByKnowledgeBaseIdAndEntityKey(kbId, key).orElseGet(() -> {
                var x = new com.shimeta.model.KnowledgeEntityDecision();
                x.setKnowledgeBaseId(kbId);
                x.setEntityKey(key);
                return x;
            });
            Set<String> tags = splitTags(d.getTags());
            Set<String> excluded = splitTags(d.getExcludedTags());
            tags.remove(t);
            excluded.remove(t);
            if ("CONFIRM".equals(act)) {
                tags.add(t);
            } else if ("EXCLUDE".equals(act)) {
                excluded.add(t);
            }
            d.setEntityName(e.getName());
            d.setTags(tags.isEmpty() ? null : String.join(",", tags));
            d.setExcludedTags(excluded.isEmpty() ? null : String.join(",", excluded));
            d.setDecidedBy(actor == null ? null : actor.getUsername());
            d.setDecidedAt(LocalDateTime.now());
            if (tags.isEmpty() && excluded.isEmpty()) {
                if (d.getId() != null) {
                    decisionRepository.delete(d);
                }
            } else {
                decisionRepository.save(d);
            }
            n++;
        }
        cache.remove(kbId);
        log.info("[审计] {} 对知识库 {} 的 {} 个条目{}标签「{}」", actor == null ? "-" : actor.getUsername(), kbId, n,
                "CONFIRM".equals(act) ? "确认" : "EXCLUDE".equals(act) ? "排除" : "撤销", t);
        return Map.of("updated", n);
    }

    public Map<String, Object> setEntityAnswer(String kbId, boolean enabled, CurrentActor actor) {
        KnowledgeBase kb = requireManage(kbId, actor);
        kb.setEntityAnswer(enabled);
        kbRepository.save(kb);
        return Map.of("entityAnswer", enabled);
    }

    /** 试一试：一个问题会怎么分层、平台直答和交给模型的名单各是什么（不看「参与回答」开关） */
    public Map<String, Object> preview(String kbId, String query, CurrentActor actor) {
        requireView(kbId, actor);
        Map<String, Object> out = new LinkedHashMap<>();
        EntityQuery.Intent intent = EntityQuery.intent(query);
        out.put("intent", intent == null ? null : intent.name());
        out.put("terms", EntityQuery.terms(query));
        EntityQuery.Result r = EntityQuery.match(query, candidates(kbId));
        out.put("matched", r != null && !r.all().isEmpty());
        if (r != null) {
            out.putAll(describe(r));
            if (!r.all().isEmpty()) {
                EntityQuery.Block b = EntityQuery.block(r, 1200);
                out.put("block", b == null ? null : b.text());
                out.put("direct", EntityQuery.direct(r).text());
            }
        }
        if (r == null || r.all().isEmpty()) {
            out.put("reason", intent == null ? "不是「有哪些」「多少家」这类问题，照常检索回答"
                    : r != null ? "符合条件的都被人工排除了，照常检索回答"
                    : "没有筛出条目（问题里没有条件词，或条件在条目里找不到），照常检索回答");
        }
        return out;
    }

    /** 分层结果的说明（试一试和调用链共用） */
    public static Map<String, Object> describe(EntityQuery.Result r) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("usedTerms", r.terms());
        out.put("secondary", r.secondary());
        out.put("confirmedCount", r.confirmed().size());
        out.put("possibleCount", r.possible().size());
        out.put("excludedCount", r.excluded().size());
        out.put("brandCount", r.brandCount());
        out.put("count", r.all().size());
        java.util.function.Function<EntityQuery.Hit, Map<String, Object>> row = h -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", h.name());
            m.put("location", h.candidate().location());
            m.put("level", h.level() == null ? "EXCLUDED" : h.level().name());
            m.put("levelLabel", h.level() == null ? "人工排除" : h.level().label);
            m.put("field", h.field());
            m.put("value", h.value());
            return m;
        };
        out.put("confirmed", r.confirmed().stream().map(row).toList());
        out.put("possible", r.possible().stream().map(row).toList());
        out.put("excluded", r.excluded().stream().map(row).toList());
        out.put("items", r.all().stream().map(row).toList());
        return out;
    }

    // ==================== 回答用 ====================

    /**
     * 一次回答的名单：分层结果、交给模型的名单（按预算裁剪后）及其展示的名称；知识库全部条目名称（答案核对用）。
     */
    public record Answer(String block, EntityQuery.Result result, List<String> knownNames, List<String> shownNames) {
        public Answer(String block, EntityQuery.Result result, List<String> knownNames) {
            this(block, result, knownNames, result == null ? List.of() : result.matches().stream().map(EntityQuery.Candidate::name).toList());
        }

        /** 实际给模型看到的名称（没展示的不算漏答） */
        public List<String> listedNames() {
            return shownNames == null ? List.of() : shownNames;
        }

        public Answer withBlock(EntityQuery.Block b) {
            return new Answer(b == null ? null : b.text(), result, knownNames, b == null ? List.of() : b.shownNames());
        }
    }

    /**
     * 枚举、统计问题：在开了「结构化条目参与回答」的知识库里筛选；不是这类问题、没筛出来时 result 为空，
     * knownNames 仍返回（用于核对回答里有没有资料外的名称）。没有任何条目时返回 null。名单文字由调用方按预算生成。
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
        if (r != null && r.all().isEmpty()) {
            r = null;
        }
        return new Answer(null, r, known, List.of());
    }

    /** 问题里是否出现了某个条目名称（检索时按「问名称」调权重用） */
    public boolean mentionsName(String kbId, String query) {
        if (kbId == null || query == null || query.isBlank()) {
            return false;
        }
        return candidates(kbId).stream().anyMatch(c -> mentioned(query, c));
    }

    /** 问题里是否点到了这个条目（名称或别名） */
    public static boolean mentioned(String text, EntityQuery.Candidate c) {
        String k = EntityParser.nameKey(c.name());
        return k.length() >= 2 && EntityParser.nameKey(text).contains(k)
                || c.aliases().stream().anyMatch(a -> EntityAliases.mentions(text, a));
    }

    /** 问题里点到名称的条目 */
    public List<EntityQuery.Candidate> named(String kbId, String query) {
        return candidates(kbId).stream().filter(c -> mentioned(query, c)).toList();
    }

    /** 取证据用：点到名称的条目在前，后面是按列举、计数匹配到的条目。知识库关了结构化名单时为空 */
    public List<EntityQuery.Candidate> relevant(String kbId, String query) {
        KnowledgeBase kb = kbRepository.findById(kbId).orElse(null);
        if (kb == null || Boolean.FALSE.equals(kb.getEntityAnswer())) {
            return List.of();
        }
        java.util.Set<EntityQuery.Candidate> out = new java.util.LinkedHashSet<>(named(kbId, query));
        EntityQuery.Result r = EntityQuery.match(query, candidates(kbId));
        if (r != null) {
            out.addAll(r.matches());
        }
        return List.copyOf(out);
    }

    /** 条目 ID → 所在文档 ID */
    public Map<String, String> documentIds(String kbId) {
        Map<String, String> ids = new LinkedHashMap<>();
        repository.findByKnowledgeBaseIdOrderByNameAsc(kbId).forEach(e -> ids.put(e.getId(), e.getDocumentId()));
        return ids;
    }

    /** 名称归一化键 → 条目 ID */
    public Map<String, String> idsByNameKey(String kbId) {
        Map<String, String> ids = new LinkedHashMap<>();
        candidates(kbId).forEach(c -> ids.putIfAbsent(EntityParser.nameKey(c.name()), c.id()));
        return ids;
    }

    List<EntityQuery.Candidate> candidates(String kbId) {
        long version = version(kbId);
        CacheEntry c = cache.get(kbId);
        if (c != null && c.version() == version) {
            return c.candidates();
        }
        List<KnowledgeEntity> entities = repository.findByKnowledgeBaseIdOrderByNameAsc(kbId);
        Map<String, Map<String, Integer>> templates = templateFields(entities);
        Map<String, com.shimeta.model.KnowledgeEntityDecision> decisions = decisions(kbId);
        List<EntityQuery.Candidate> list = new ArrayList<>();
        for (KnowledgeEntity e : entities) {
            if (!KnowledgeEntity.ACTIVE.equals(e.getStatus())) {
                continue;
            }
            Map<String, String> attrs = attrs(e);
            var d = decisions.get(entityKey(e.getName(), location(attrs)));
            list.add(candidate(e, attrs, d == null ? Set.of() : splitTags(d.getTags()),
                    d == null ? Set.of() : splitTags(d.getExcludedTags()), templates.getOrDefault(e.getId(), Map.of())));
        }
        cache.put(kbId, new CacheEntry(version, list));
        return list;
    }

    static EntityQuery.Candidate candidate(KnowledgeEntity e, Map<String, String> attrs) {
        return candidate(e, attrs, Set.of(), Set.of(), Map.of());
    }

    static EntityQuery.Candidate candidate(KnowledgeEntity e, Map<String, String> attrs, Set<String> tags, Set<String> excluded,
                                           Map<String, Integer> templateFields) {
        return new EntityQuery.Candidate(e.getId(), e.getKnowledgeBaseId(), e.getName(), location(attrs), e.getCategory(),
                attrs, tags, excluded, templateFields, list(e.getAliases()));
    }

    static List<String> list(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return new ObjectMapper().readValue(json, new TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }

    private String jsonList(List<String> values) {
        try {
            return mapper.writeValueAsString(values);
        } catch (Exception e) {
            return "[]";
        }
    }

    /** 不算「照抄」的字段：位置、分类、时间这些天然会重复 */
    static final Set<String> NATURAL_REPEAT = Set.of("位置", "楼层", "区域", "铺位号", "分类", "类别", "类型", "所属分类",
            "经营品类", "品类", "业态", "营业时间", "时间", "电话", "联系电话");
    static final int TEMPLATE_MIN_COUNT = 5;
    static final int TEMPLATE_MIN_LENGTH = 8;

    /**
     * 识别批量照抄的字段：同一知识库里，一个长文本字段（主营范围、特色等）的值一字不差出现在至少 5 个条目里。
     * 只是降权提示，不删除、不停用。返回 条目 ID → (字段名 → 出现次数)。
     */
    static Map<String, Map<String, Integer>> templateFields(List<KnowledgeEntity> entities) {
        Map<String, Integer> counts = new HashMap<>();
        Map<String, Map<String, String>> attrsById = new HashMap<>();
        ObjectMapper m = new ObjectMapper();
        for (KnowledgeEntity e : entities) {
            Map<String, String> attrs;
            try {
                attrs = e.getAttributes() == null ? Map.of()
                        : m.readValue(e.getAttributes(), new TypeReference<LinkedHashMap<String, String>>() {
                        });
            } catch (Exception ex) {
                attrs = Map.of();
            }
            attrsById.put(e.getId(), attrs);
            for (Map.Entry<String, String> a : attrs.entrySet()) {
                String v = a.getValue() == null ? "" : a.getValue().replaceAll("\\s", "");
                if (!NATURAL_REPEAT.contains(a.getKey().strip()) && v.length() >= TEMPLATE_MIN_LENGTH) {
                    counts.merge(a.getKey().strip() + "\u0001" + v, 1, Integer::sum);
                }
            }
        }
        Map<String, Map<String, Integer>> out = new HashMap<>();
        attrsById.forEach((id, attrs) -> {
            Map<String, Integer> t = new LinkedHashMap<>();
            for (Map.Entry<String, String> a : attrs.entrySet()) {
                String v = a.getValue() == null ? "" : a.getValue().replaceAll("\\s", "");
                Integer n = counts.get(a.getKey().strip() + "\u0001" + v);
                if (n != null && n >= TEMPLATE_MIN_COUNT) {
                    t.put(a.getKey().strip(), n);
                }
            }
            if (!t.isEmpty()) {
                out.put(id, t);
            }
        });
        return out;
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
        return repository.countByKnowledgeBaseId(kbId) * 100_000L
                + (decisionRepository == null ? 0 : decisionRepository.findByKnowledgeBaseId(kbId).size());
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
        if (decisionRepository != null) {
            decisionRepository.deleteByKnowledgeBaseId(kbId);
        }
        cache.remove(kbId);
    }
}
