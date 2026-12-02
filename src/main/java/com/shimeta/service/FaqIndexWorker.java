package com.shimeta.service;

import com.shimeta.model.EmbeddingConfig;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.rag.cache.SemanticCacheService;
import com.shimeta.repository.KnowledgeFaqRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * FAQ 后台建索引（批量导入、批量改分类、重试失败）：按知识库逐批处理 {@code PENDING} 的 FAQ。
 * 单线程处理，同一知识库同时只有一个任务；重建索引进行中时让路，稍后再处理；程序启动时接着处理上次没处理完的。
 * 任何一轮因数据库等原因中断，都会延迟后整轮重来，FAQ 不会一直停在「索引中」。
 */
@Service
public class FaqIndexWorker {

    private static final Logger log = LoggerFactory.getLogger(FaqIndexWorker.class);
    static final int MAX_ATTEMPTS = 3;
    static final long REBUILD_RETRY_SECONDS = 15;
    static final long RECOVER_RETRY_SECONDS = 30;
    static final long STARTUP_RETRY_SECONDS = 60;
    static final int CACHE_CLEAR_ATTEMPTS = 3;

    private final KnowledgeBaseService knowledgeBaseService;
    private final KnowledgeFaqRepository faqRepository;
    private final EmbeddingConfigService embeddingConfigService;
    private final KnowledgeIndexRebuildService rebuildService;
    private final ObjectProvider<SemanticCacheService> semanticCache;
    private final int batchSize;
    private final long backoffMillis;
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "faq-indexer");
        t.setDaemon(true);
        return t;
    });

    public FaqIndexWorker(KnowledgeBaseService knowledgeBaseService,
                          KnowledgeFaqRepository faqRepository,
                          EmbeddingConfigService embeddingConfigService,
                          KnowledgeIndexRebuildService rebuildService,
                          ObjectProvider<SemanticCacheService> semanticCache,
                          @Value("${app.faq.index-batch-size:20}") int batchSize,
                          @Value("${app.faq.index-backoff-ms:1000}") long backoffMillis) {
        this.knowledgeBaseService = knowledgeBaseService;
        this.faqRepository = faqRepository;
        this.embeddingConfigService = embeddingConfigService;
        this.rebuildService = rebuildService;
        this.semanticCache = semanticCache;
        this.batchSize = Math.max(1, batchSize);
        this.backoffMillis = Math.max(0, backoffMillis);
    }

    /** 程序启动后，接着处理重启前没建完索引的 FAQ；查询失败时稍后再扫 */
    @EventListener(ApplicationReadyEvent.class)
    public void resumePending() {
        if (!scanPending()) {
            executor.schedule(this::resumePending, STARTUP_RETRY_SECONDS, TimeUnit.SECONDS);
        }
    }

    /** 找出所有有 PENDING FAQ 的知识库并安排处理；查询失败返回 false。包内可见供测试调用 */
    boolean scanPending() {
        try {
            for (String kbId : faqRepository.findKnowledgeBaseIdsByIndexStatus(KnowledgeFaq.INDEX_PENDING)) {
                schedule(kbId);
            }
            return true;
        } catch (Exception e) {
            log.warn("检查待建索引的 FAQ 失败，{} 秒后重试: {}", STARTUP_RETRY_SECONDS, e.getMessage());
            return false;
        }
    }

    /** 安排处理这个知识库里等待建索引的 FAQ；已经在排队时不重复安排 */
    public void schedule(String kbId) {
        schedule(kbId, 0);
    }

    /**
     * 在后台线程清空知识库的语义缓存（批量导入覆盖了已有 FAQ 时由事务提交后调用）。
     * 放到后台线程执行：提交后的回调里调用会加入已提交的事务，删除不会真正提交，失败还会挡住后面的回调。
     * 失败时重试；即使都失败，后台重建这些 FAQ 的索引时也会再清一次缓存
     */
    public void clearCacheLater(String kbId) {
        if (kbId == null) {
            return;
        }
        executor.execute(() -> clearCache(kbId));
    }

    /** 包内可见供测试同步调用 */
    boolean clearCache(String kbId) {
        SemanticCacheService cache = semanticCache.getIfAvailable();
        if (cache == null) {
            return true;
        }
        for (int attempt = 1; attempt <= CACHE_CLEAR_ATTEMPTS; attempt++) {
            try {
                cache.clearCache(kbId);
                return true;
            } catch (Exception e) {
                log.warn("清空语义缓存失败 kb={} 第 {} 次: {}", kbId, attempt, e.getMessage());
                sleep(backoffMillis * attempt);
            }
        }
        return false;
    }

    /** 测试用：这个知识库是否已在排队 */
    boolean isQueued(String kbId) {
        return queued.contains(kbId);
    }

    void schedule(String kbId, long delaySeconds) {
        if (kbId != null && queued.add(kbId)) {
            executor.schedule(() -> process(kbId), delaySeconds, TimeUnit.SECONDS);
        }
    }

    /** 处理一个知识库里所有 PENDING 的 FAQ；包内可见供测试同步调用 */
    void process(String kbId) {
        queued.remove(kbId);
        try {
            processPending(kbId);
        } catch (Exception e) {
            // 批次外的失败（查询待处理列表、读向量配置、记录失败状态时数据库短暂中断等）：稍后整轮重来
            log.warn("FAQ 后台建索引本轮中断 kb={}，{} 秒后重试: {}", kbId, RECOVER_RETRY_SECONDS, e.getMessage());
            schedule(kbId, RECOVER_RETRY_SECONDS);
        }
    }

    private void processPending(String kbId) {
        Set<String> seen = new HashSet<>();
        int indexed = 0;
        int failed = 0;
        while (true) {
            if (rebuildService.isRunning(kbId)) {
                // 重建索引会处理它开始时已有的 FAQ；之后导入的等重建结束再处理
                schedule(kbId, REBUILD_RETRY_SECONDS);
                return;
            }
            List<String> ids = faqRepository.findIdsByIndexStatus(kbId, KnowledgeFaq.INDEX_PENDING, PageRequest.of(0, batchSize));
            List<String> fresh = ids.stream().filter(seen::add).toList();
            if (fresh.isEmpty()) {
                break;
            }
            EmbeddingConfig embeddingConfig = embeddingConfigService.getActiveConfig().orElse(null);
            for (String faqId : fresh) {
                if (indexOne(kbId, faqId, embeddingConfig)) {
                    indexed++;
                } else {
                    failed++;
                }
            }
        }
        if (indexed + failed > 0) {
            log.info("FAQ 后台建索引完成 kb={}：成功 {} 条，失败 {} 条", kbId, indexed, failed);
        }
    }

    /**
     * 建一条的索引，失败重试；用尽重试后记为失败。
     * 记录失败状态本身出错时异常向上抛，由 {@link #process} 让整轮延迟重来，避免这条一直停在 PENDING 没人处理
     */
    private boolean indexOne(String kbId, String faqId, EmbeddingConfig embeddingConfig) {
        String lastError = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            boolean done;
            try {
                done = knowledgeBaseService.indexPendingFaq(kbId, faqId, embeddingConfig);
            } catch (Exception e) {
                lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                log.warn("FAQ 建索引失败 kb={} faq={} 第 {} 次: {}", kbId, faqId, attempt, lastError);
                if (attempt < MAX_ATTEMPTS) {
                    sleep(backoffMillis * (1L << (attempt - 1)));
                }
                continue;
            }
            if (!done) {
                // FAQ 已删除或已被别的流程处理；仍是 PENDING 说明处理不了（例如知识库不存在了），标成失败避免反复处理
                knowledgeBaseService.markFaqIndexFailed(faqId, "知识库不存在或索引未配置");
                return false;
            }
            return true;
        }
        knowledgeBaseService.markFaqIndexFailed(faqId, lastError);
        return false;
    }

    private static void sleep(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
