package com.shimeta.service;

import com.shimeta.model.EmbeddingConfig;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.rag.SpringAiKnowledgeBaseProvider;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.storage.ObjectStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 重建通用知识库的索引：用上传时保存的原件，逐个文档重新解析、切片、向量化，替换原来的切片。
 * 解析或切片方式升级后（例如 3.2 给切片加上下文标题）让已有文档生效。后台逐个处理，页面轮询进度。
 */
@Service
public class KnowledgeIndexRebuildService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeIndexRebuildService.class);
    private static final int MAX_ERRORS = 20;

    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";

    /** 重建进度。total、done、skipped、failed 包含文档和 FAQ；chunks 只统计文档切片。 */
    public record Status(String state, int total, int done, int rebuilt, int skipped, int failed, int chunks,
                         int totalDocuments, int totalFaqs, int rebuiltFaqs,
                         String currentDocument, List<String> errors,
                         LocalDateTime startedAt, LocalDateTime finishedAt) {
        static Status idle() {
            return new Status("IDLE", 0, 0, 0, 0, 0, 0, 0, 0, 0, null, List.of(), null, null);
        }
    }

    private final KnowledgeBaseService knowledgeBaseService;
    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeFaqRepository faqRepository;
    private final EmbeddingConfigService embeddingConfigService;
    private final ObjectStorageService objectStorageService;
    private final SpringAiKnowledgeBaseProvider springAiProvider;
    private com.shimeta.service.figure.KnowledgeImageItemService imageItems;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setImageItems(@org.springframework.context.annotation.Lazy com.shimeta.service.figure.KnowledgeImageItemService imageItems) {
        this.imageItems = imageItems;
    }
    private final Map<String, Status> statuses = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kb-index-rebuild");
        t.setDaemon(true);
        return t;
    });

    public KnowledgeIndexRebuildService(KnowledgeBaseService knowledgeBaseService,
                                        KnowledgeDocumentRepository documentRepository,
                                        KnowledgeFaqRepository faqRepository,
                                        EmbeddingConfigService embeddingConfigService,
                                        ObjectStorageService objectStorageService,
                                        SpringAiKnowledgeBaseProvider springAiProvider) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.documentRepository = documentRepository;
        this.faqRepository = faqRepository;
        this.embeddingConfigService = embeddingConfigService;
        this.objectStorageService = objectStorageService;
        this.springAiProvider = springAiProvider;
    }

    public Status status(String kbId, CurrentActor actor) {
        knowledgeBaseService.requireManageable(kbId, actor);
        return statuses.getOrDefault(kbId, Status.idle());
    }

    /** 这个知识库是否正在重建索引；FAQ 后台建索引据此避让 */
    public boolean isRunning(String kbId) {
        Status s = statuses.get(kbId);
        return s != null && RUNNING.equals(s.state());
    }

    /** 开始重建；已经在重建时直接返回当前进度 */
    public synchronized Status start(String kbId, CurrentActor actor) {
        KnowledgeBase kb = knowledgeBaseService.requireManageable(kbId, actor);
        if (!"SPRING_AI".equalsIgnoreCase(kb.getProvider())) {
            throw new IllegalArgumentException("只有通用知识库可以重建索引，Dify 知识库由 Dify 处理");
        }
        Status current = statuses.get(kbId);
        if (current != null && RUNNING.equals(current.state())) {
            return current;
        }
        List<KnowledgeDocument> docs = new ArrayList<>(documentRepository.findByKnowledgeBaseId(kbId));
        docs.sort(Comparator.comparing(KnowledgeDocument::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())));
        List<KnowledgeFaq> faqs = faqRepository.findByKnowledgeBaseId(kbId);
        EmbeddingConfig embeddingConfig = embeddingConfigService.getActiveConfig().orElse(null);
        Status started = new Status(RUNNING, docs.size() + faqs.size(), 0, 0, 0, 0, 0,
                docs.size(), faqs.size(), 0, null, List.of(), LocalDateTime.now(), null);
        statuses.put(kbId, started);
        executor.submit(() -> run(kb, docs, faqs, embeddingConfig, started));
        return started;
    }

    private void run(KnowledgeBase kb, List<KnowledgeDocument> docs, List<KnowledgeFaq> faqs,
                     EmbeddingConfig embeddingConfig, Status started) {
        String kbId = kb.getId();
        int done = 0;
        int rebuilt = 0;
        int rebuiltFaqs = 0;
        int skipped = 0;
        int failed = 0;
        int chunks = 0;
        List<String> errors = new ArrayList<>();
        for (KnowledgeDocument doc : docs) {
            statuses.put(kbId, new Status(RUNNING, started.total(), done, rebuilt, skipped, failed, chunks,
                    docs.size(), faqs.size(), rebuiltFaqs, doc.getName(), List.copyOf(errors), started.startedAt(), null));
            try {
                if (doc.getExternalDocId() == null || doc.getExternalDocId().isBlank()) {
                    skipped++;
                    addError(errors, doc.getName() + "：没有切片记录，已跳过");
                } else if (com.shimeta.model.KnowledgeFigure.isImageItemDoc(doc.getExternalDocId())) {
                    // 图片库的图：原件是图片，不按文档重新解析；按说明和识别结果重建它的检索切片（重新向量化）
                    if (imageItems != null) {
                        imageItems.reindex(kb, doc);
                    }
                    rebuilt++;
                } else if (doc.getObjectKey() == null || doc.getObjectKey().isBlank() || !objectStorageService.exists(doc.getObjectKey())) {
                    skipped++;
                    addError(errors, doc.getName() + "：找不到上传时保存的原件，已跳过（可删除后重新上传）");
                } else {
                    byte[] bytes;
                    try (InputStream in = objectStorageService.getObject(doc.getObjectKey())) {
                        bytes = in.readAllBytes();
                    }
                    // 沿用文档上传时的分块设置
                    chunks += springAiProvider.rebuildDocument(kb.getExternalDatasetId(),
                            doc.getExternalDocId(), doc.getName(), bytes, embeddingConfig,
                            doc.getChunkSettings() == null ? null
                                    : com.shimeta.rag.pipeline.ChunkSettings.stored(doc.getChunkSettings()));
                    rebuilt++;
                }
            } catch (Exception e) {
                failed++;
                addError(errors, doc.getName() + "：" + e.getMessage());
                log.warn("重建文档索引失败 kb={} doc={}: {}", kbId, doc.getId(), e.getMessage());
            }
            done++;
        }
        for (KnowledgeFaq faq : faqs) {
            String name = "FAQ「" + faq.getQuestion() + "」";
            statuses.put(kbId, new Status(RUNNING, started.total(), done, rebuilt, skipped, failed, chunks,
                    docs.size(), faqs.size(), rebuiltFaqs, name, List.copyOf(errors), started.startedAt(), null));
            try {
                if (knowledgeBaseService.rebuildFaqIndex(kb, faq.getId(), embeddingConfig)) {
                    rebuiltFaqs++;
                } else {
                    skipped++;
                    addError(errors, name + "：FAQ 已不存在，已跳过");
                }
            } catch (Exception e) {
                failed++;
                addError(errors, name + "：" + e.getMessage());
                log.warn("重建 FAQ 索引失败 kb={} faq={}: {}", kbId, faq.getId(), e.getMessage());
            }
            done++;
        }

        String state = failed > 0 && rebuilt + rebuiltFaqs == 0 ? FAILED : DONE;
        if (embeddingConfig != null && rebuilt + rebuiltFaqs > 0 && skipped == 0 && failed == 0) {
            try {
                knowledgeBaseService.updateRebuiltEmbeddingMetadata(kbId, embeddingConfig);
            } catch (Exception e) {
                state = FAILED;
                addError(errors, "更新知识库向量模型名称失败：" + e.getMessage());
                log.warn("更新知识库向量模型名称失败 kb={}: {}", kbId, e.getMessage());
            }
        }
        statuses.put(kbId, new Status(state, started.total(), done, rebuilt, skipped, failed, chunks,
                docs.size(), faqs.size(), rebuiltFaqs, null, List.copyOf(errors), started.startedAt(), LocalDateTime.now()));
        log.info("知识库索引重建结束 kb={} state={}: 重建 {} 个文档、{} 条 FAQ，跳过 {}，失败 {}，文档切片 {} 个",
                kbId, state, rebuilt, rebuiltFaqs, skipped, failed, chunks);
    }

    private static void addError(List<String> errors, String message) {
        if (errors.size() < MAX_ERRORS) {
            errors.add(message);
        }
    }
}
