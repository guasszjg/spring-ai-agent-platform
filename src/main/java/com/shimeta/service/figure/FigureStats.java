package com.shimeta.service.figure;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.repository.KnowledgeDocumentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 每份文档的图片处理统计（knowledge_documents.figure_stats，V80，JSON）：
 * extractMs（最近一次取图耗时）、extractedAt、figures（取出几张）、recognizeCalls（实际调用识别模型次数）、
 * cacheHits（命中识别缓存、没花钱的次数）、tokens（识别用掉的 token）、recognizeMs（识别累计耗时）、failed（识别失败张数）。
 * 每次重新取图时清零重算；识别是取图之后陆续完成的，逐张累加。
 */
@Component
public class FigureStats {

    private static final Logger log = LoggerFactory.getLogger(FigureStats.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KnowledgeDocumentRepository documentRepository;
    private final TransactionTemplate tx;
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public FigureStats(KnowledgeDocumentRepository documentRepository, TransactionTemplate tx) {
        this.documentRepository = documentRepository;
        this.tx = tx;
    }

    /** 取图完成：清零，记取图耗时和张数 */
    public void extracted(String documentId, long ms, int figures) {
        update(documentId, m -> {
            m.clear();
            m.put("extractMs", ms);
            m.put("extractedAt", LocalDateTime.now().withNano(0).toString());
            m.put("figures", figures);
        });
    }

    /** 一张图识别完：called 为真时是真的调了模型（花钱），否则是命中缓存 */
    public void recognized(String documentId, boolean called, long tokens, long ms, boolean failed) {
        update(documentId, m -> {
            if (called) {
                add(m, "recognizeCalls", 1);
                add(m, "tokens", tokens);
            } else {
                add(m, "cacheHits", 1);
            }
            add(m, "recognizeMs", ms);
            if (failed) {
                add(m, "failed", 1);
            }
        });
    }

    private static void add(Map<String, Object> m, String key, long v) {
        Object old = m.get(key);
        m.put(key, (old instanceof Number n ? n.longValue() : 0L) + v);
    }

    void update(String documentId, Consumer<Map<String, Object>> change) {
        if (documentId == null) {
            return;
        }
        Object lock = locks.computeIfAbsent(documentId, k -> new Object());
        synchronized (lock) {
            try {
                tx.executeWithoutResult(s -> documentRepository.findById(documentId).ifPresent(d -> {
                    Map<String, Object> m = read(d.getFigureStats());
                    change.accept(m);
                    try {
                        documentRepository.updateFigureStats(documentId, MAPPER.writeValueAsString(m));
                    } catch (Exception e) {
                        log.debug("写图片统计失败 doc={}: {}", documentId, e.getMessage());
                    }
                }));
            } catch (RuntimeException e) {
                log.debug("写图片统计失败 doc={}: {}", documentId, e.getMessage());
            }
        }
        if (locks.size() > 500) {
            locks.clear();
        }
    }

    static Map<String, Object> read(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return new LinkedHashMap<>(MAPPER.readValue(json, new TypeReference<Map<String, Object>>() { }));
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }
}
