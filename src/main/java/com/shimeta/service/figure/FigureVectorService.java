package com.shimeta.service.figure;

import com.shimeta.model.EmbeddingConfig;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.model.KnowledgeFigureVector;
import com.shimeta.rag.parser.FigureExtractor;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeFigureRepository;
import com.shimeta.repository.KnowledgeFigureVectorRepository;
import com.shimeta.service.EmbeddingConfigService;
import com.shimeta.service.LlmGatewayService;
import com.shimeta.service.MultimodalEmbeddingClient;
import com.shimeta.storage.ObjectStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * M4 跨模态检索：用多模态向量模型给图片算向量，按画面内容找图。
 * <ul>
 *   <li>模型是「模型网关 › 向量模型」里设为「图片向量」的那个，和文字向量模型分开，文字索引不用重建；</li>
 *   <li>知识库开了「以图检索」才算向量、才参与检索；模型是云端服务时要知识库开了「允许云端识图」；</li>
 *   <li>新图在后台定时补算（默认每 2 分钟看一次），也可以手动「补算图片向量」；每张图只算一次，图片内容变了或换了模型才重算；</li>
 *   <li>用户问题用同一个模型算向量，和图片向量比，达到门槛的图补进回答配图（关联方式 IMAGE_VECTOR）；也能用一张图找相似的图。</li>
 * </ul>
 */
@Component
public class FigureVectorService {

    private static final Logger log = LoggerFactory.getLogger(FigureVectorService.class);

    public static final double DEFAULT_THRESHOLD = 0.4;
    /** 每次回答最多补几张按画面找到的图 */
    public static final int MAX_ANSWER_HITS = 2;
    static final int SWEEP_BATCH = 300;
    static final int MAX_FAILURES_IN_ROW = 3;

    /** 用哪个模型、指纹、是不是云端；不能用时 reason 说明原因 */
    public record ModelState(EmbeddingConfig config, String fingerprint, boolean cloud, String reason) {
        public boolean available() {
            return config != null && reason == null;
        }
    }

    public record Hit(String figureId, String knowledgeBaseId, double score) {
    }

    /** 补算进度：total 要算的张数，done 已算，failed 失败 */
    public record Progress(boolean running, int total, int done, int failed, String lastError) {
    }

    private record Cached(String fingerprint, List<String> ids, List<float[]> vectors) {
    }

    private final EmbeddingConfigService configService;
    private final MultimodalEmbeddingClient client;
    private final KnowledgeFigureVectorRepository vectorRepository;
    private final KnowledgeFigureRepository figureRepository;
    private final KnowledgeBaseRepository kbRepository;
    private final ObjectStorageService storage;
    private final TransactionTemplate tx;
    private final int maxSide;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "figure-vector");
        t.setDaemon(true);
        return t;
    });
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final Map<String, Progress> progress = new ConcurrentHashMap<>();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private final Map<String, float[]> queryCache = new ConcurrentHashMap<>();
    private static final int QUERY_CACHE_MAX = 300;

    public FigureVectorService(EmbeddingConfigService configService, MultimodalEmbeddingClient client,
                               KnowledgeFigureVectorRepository vectorRepository, KnowledgeFigureRepository figureRepository,
                               KnowledgeBaseRepository kbRepository, ObjectStorageService storage, TransactionTemplate tx,
                               @Value("${app.figures.vector-max-side:1024}") int maxSide) {
        this.configService = configService;
        this.client = client;
        this.vectorRepository = vectorRepository;
        this.figureRepository = figureRepository;
        this.kbRepository = kbRepository;
        this.storage = storage;
        this.tx = tx;
        this.maxSide = maxSide;
    }

    // ==================== 模型和开关 ====================

    static String fingerprint(EmbeddingConfig c) {
        String raw = String.join("|", Objects.toString(c.getRequestFormat(), ""),
                MultimodalEmbeddingClient.endpoint(c.getBaseUrl(), c.getRequestFormat()), Objects.toString(c.getModelName(), ""));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 这个知识库能不能用图片向量（不看开关） */
    public ModelState model(KnowledgeBase kb) {
        Optional<EmbeddingConfig> cfg = configService.getImageConfig();
        if (cfg.isEmpty()) {
            return new ModelState(null, null, false, "没有设置图片向量模型（模型网关 › 向量模型 › 设为图片向量）");
        }
        EmbeddingConfig c = cfg.get();
        boolean cloud = !LlmGatewayService.isLocalEndpoint(MultimodalEmbeddingClient.endpoint(c.getBaseUrl(), c.getRequestFormat()));
        if (cloud && (kb == null || !Boolean.TRUE.equals(kb.getCloudImageRecognitionAllowed()))) {
            return new ModelState(c, fingerprint(c), true, "图片向量模型是云端服务，知识库没有开启「允许云端识图」");
        }
        return new ModelState(c, fingerprint(c), cloud, null);
    }

    public static boolean switchedOn(KnowledgeBase kb) {
        return kb != null && kb.textImageMode() && Boolean.TRUE.equals(kb.getFigureVectorSearch())
                && !Boolean.FALSE.equals(kb.getEnabled()) && "SPRING_AI".equalsIgnoreCase(kb.getProvider());
    }

    public static double threshold(KnowledgeBase kb) {
        Double t = kb == null ? null : kb.getFigureVectorThreshold();
        return t == null || t <= 0 || t >= 1 ? DEFAULT_THRESHOLD : t;
    }

    /** 已算好向量的张数（当前模型） */
    public long vectorCount(KnowledgeBase kb) {
        ModelState m = model(kb);
        return m.fingerprint() == null ? 0 : vectorRepository.findDone(kb.getId(), m.fingerprint()).size();
    }

    public Progress progress(String kbId) {
        return progress.getOrDefault(kbId, new Progress(running.contains(kbId), 0, 0, 0, null));
    }

    // ==================== 算向量 ====================

    /** 还要算的图：启用的、当前模型没算过或图片内容变了的 */
    List<KnowledgeFigure> todo(KnowledgeBase kb, String fp) {
        Map<String, String> done = new HashMap<>();
        for (Object[] row : vectorRepository.findDone(kb.getId(), fp)) {
            done.put((String) row[0], (String) row[1]);
        }
        List<KnowledgeFigure> out = new ArrayList<>();
        for (KnowledgeFigure f : figureRepository.findByKnowledgeBaseId(kb.getId())) {
            if (Boolean.FALSE.equals(f.getEnabled()) || f.getObjectKey() == null) {
                continue;
            }
            if (!done.containsKey(f.getId()) || !Objects.equals(done.get(f.getId()), f.getSha256())) {
                out.add(f);
            }
        }
        return out;
    }

    /** 估算：要算几张 */
    public int pendingCount(KnowledgeBase kb) {
        ModelState m = model(kb);
        return m.available() ? todo(kb, m.fingerprint()).size() : 0;
    }

    /** 后台补算这个知识库（已在算时不重复） */
    public boolean buildAsync(String kbId) {
        if (running.contains(kbId)) {
            return false;
        }
        worker.submit(() -> build(kbId, Integer.MAX_VALUE));
        return true;
    }

    /** 定时补算开了「以图检索」的知识库里的新图，顺便清掉已删除图片的向量 */
    @Scheduled(initialDelayString = "${app.figures.vector-sweep-delay-ms:90000}",
            fixedDelayString = "${app.figures.vector-sweep-ms:120000}")
    public void sweep() {
        for (KnowledgeBase kb : kbRepository.findAll()) {
            if (switchedOn(kb) && !running.contains(kb.getId())) {
                worker.submit(() -> build(kb.getId(), SWEEP_BATCH));
            }
        }
    }

    void build(String kbId, int limit) {
        if (!running.add(kbId)) {
            return;
        }
        int done = 0;
        int failed = 0;
        int total = 0;
        String lastError = null;
        try {
            KnowledgeBase kb = kbRepository.findById(kbId).orElse(null);
            if (!switchedOn(kb)) {
                return;
            }
            prune(kb);
            ModelState m = model(kb);
            if (!m.available()) {
                progress.put(kbId, new Progress(false, 0, 0, 0, m.reason()));
                return;
            }
            List<KnowledgeFigure> todo = todo(kb, m.fingerprint());
            total = Math.min(todo.size(), limit);
            if (total == 0) {
                progress.put(kbId, new Progress(false, 0, 0, 0, null));
                return;
            }
            MultimodalEmbeddingClient.Target target = configService.imageTarget(m.config());
            int inRow = 0;
            for (KnowledgeFigure f : todo.subList(0, total)) {
                progress.put(kbId, new Progress(true, total, done, failed, lastError));
                try {
                    byte[] image;
                    try (InputStream in = storage.getObject(f.getObjectKey())) {
                        image = FigureExtractor.forRecognition(in.readAllBytes(), maxSide);
                    }
                    String mime = "jpg".equals(FigureExtractor.sniffFormat(image)) ? "image/jpeg" : "image/png";
                    float[] v = client.embedImage(target, image, mime, Duration.ofSeconds(60));
                    vectorRepository.save(new KnowledgeFigureVector(f.getId(), kbId, m.fingerprint(), f.getSha256(), toBytes(v), v.length));
                    done++;
                    inRow = 0;
                } catch (Exception e) {
                    failed++;
                    inRow++;
                    lastError = String.valueOf(e.getMessage());
                    log.warn("图片向量计算失败 kb={} figure={}: {}", kbId, f.getId(), e.getMessage());
                    if (inRow >= MAX_FAILURES_IN_ROW) {
                        lastError = "连续 " + inRow + " 张失败，先停下：" + lastError;
                        break;
                    }
                }
            }
            if (done > 0) {
                log.info("图片向量补算 kb={}: 成功 {} 张，失败 {} 张", kbId, done, failed);
            }
        } catch (RuntimeException e) {
            lastError = e.getMessage();
            log.warn("图片向量补算失败 kb={}: {}", kbId, e.getMessage());
        } finally {
            cache.remove(kbId);
            progress.put(kbId, new Progress(false, total, done, failed, lastError));
            running.remove(kbId);
        }
    }

    /** 删掉已经不在的图的向量 */
    private void prune(KnowledgeBase kb) {
        Set<String> live = new HashSet<>();
        for (KnowledgeFigure f : figureRepository.findByKnowledgeBaseId(kb.getId())) {
            live.add(f.getId());
        }
        List<String> gone = vectorRepository.findFigureIdsByKnowledgeBaseId(kb.getId()).stream()
                .filter(id -> !live.contains(id)).toList();
        if (!gone.isEmpty()) {
            tx.executeWithoutResult(s -> vectorRepository.deleteByFigureIdIn(gone));
            cache.remove(kb.getId());
        }
    }

    /** 关掉以图检索或删除知识库时清掉向量 */
    public void clear(String kbId) {
        tx.executeWithoutResult(s -> vectorRepository.deleteByKnowledgeBaseId(kbId));
        cache.remove(kbId);
        progress.remove(kbId);
    }

    // ==================== 检索 ====================

    /** 用户问题（文字）找图：只查开了以图检索、模型可用的知识库；结果按相似度从高到低，每个知识库用自己的门槛 */
    public List<Hit> searchText(Collection<String> kbIds, String query, int max) {
        if (query == null || query.isBlank() || max <= 0) {
            return List.of();
        }
        return search(kbIds, max, null, m -> queryVector(m, query.strip()));
    }

    /** 一张图找相似的图；threshold 为空用知识库的门槛 */
    public List<Hit> searchImage(Collection<String> kbIds, byte[] image, int max, Double threshold) {
        if (image == null || image.length == 0 || max <= 0) {
            return List.of();
        }
        return search(kbIds, max, threshold, m -> {
            byte[] scaled = FigureExtractor.forRecognition(image, maxSide);
            String mime = "jpg".equals(FigureExtractor.sniffFormat(scaled)) ? "image/jpeg" : "image/png";
            return client.embedImage(configService.imageTarget(m.config()), scaled, mime, Duration.ofSeconds(30));
        });
    }

    private interface QueryEncoder {
        float[] encode(ModelState m) throws Exception;
    }

    private List<Hit> search(Collection<String> kbIds, int max, Double thresholdOverride, QueryEncoder encoder) {
        if (kbIds == null || kbIds.isEmpty()) {
            return List.of();
        }
        Map<String, float[]> qByFp = new HashMap<>();
        List<Hit> hits = new ArrayList<>();
        for (String kbId : new java.util.LinkedHashSet<>(kbIds)) {
            KnowledgeBase kb = kbId == null ? null : kbRepository.findById(kbId).orElse(null);
            if (!switchedOn(kb)) {
                continue;
            }
            ModelState m = model(kb);
            if (!m.available()) {
                continue;
            }
            Cached c = vectors(kb.getId(), m.fingerprint());
            if (c.ids().isEmpty()) {
                continue;
            }
            float[] q = qByFp.get(m.fingerprint());
            if (q == null) {
                try {
                    q = encoder.encode(m);
                } catch (Exception e) {
                    throw new IllegalStateException("计算问题向量失败：" + e.getMessage(), e);
                }
                qByFp.put(m.fingerprint(), q);
            }
            double min = thresholdOverride != null ? thresholdOverride : threshold(kb);
            for (int i = 0; i < c.ids().size(); i++) {
                double s = MultimodalEmbeddingClient.dot(q, c.vectors().get(i));
                if (s >= min) {
                    hits.add(new Hit(c.ids().get(i), kb.getId(), Math.round(s * 10000.0) / 10000.0));
                }
            }
        }
        hits.sort(Comparator.comparingDouble(Hit::score).reversed());
        return hits.size() > max ? new ArrayList<>(hits.subList(0, max)) : hits;
    }

    /** 不看门槛，列出最像的几张（召回测试里看分数调门槛用） */
    public List<Hit> topText(String kbId, String query, int max) {
        return searchWithThreshold(kbId, query, max);
    }

    private List<Hit> searchWithThreshold(String kbId, String query, int max) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        return search(List.of(kbId), max, -1.0, m -> queryVector(m, query.strip()));
    }

    private float[] queryVector(ModelState m, String query) {
        String key = m.fingerprint() + "|" + query;
        float[] v = queryCache.get(key);
        if (v != null) {
            return v;
        }
        v = client.embedText(configService.imageTarget(m.config()), query, true, Duration.ofSeconds(20));
        if (queryCache.size() >= QUERY_CACHE_MAX) {
            queryCache.clear();
        }
        queryCache.put(key, v);
        return v;
    }

    private Cached vectors(String kbId, String fp) {
        Cached c = cache.get(kbId);
        if (c != null && c.fingerprint().equals(fp)) {
            return c;
        }
        List<String> ids = new ArrayList<>();
        List<float[]> vecs = new ArrayList<>();
        for (KnowledgeFigureVector v : vectorRepository.findByKnowledgeBaseIdAndModelFp(kbId, fp)) {
            float[] vec = fromBytes(v.getVector());
            if (vec.length > 0) {
                ids.add(v.getFigureId());
                vecs.add(vec);
            }
        }
        c = new Cached(fp, ids, vecs);
        cache.put(kbId, c);
        return c;
    }

    /** 状态（知识库图文设置页用） */
    public Map<String, Object> status(KnowledgeBase kb) {
        Map<String, Object> out = new LinkedHashMap<>();
        ModelState m = model(kb);
        out.put("vectorModel", m.config() == null ? null
                : Map.of("name", m.config().getName(), "model", m.config().getModelName(), "cloud", m.cloud()));
        out.put("vectorReason", m.reason());
        out.put("vectorThreshold", threshold(kb));
        out.put("vectorizedCount", m.fingerprint() == null ? 0 : vectorRepository.findDone(kb.getId(), m.fingerprint()).size());
        out.put("vectorPending", m.available() ? todo(kb, m.fingerprint()).size() : 0);
        out.put("vectorProgress", progress(kb.getId()));
        return out;
    }

    static byte[] toBytes(float[] v) {
        ByteBuffer buf = ByteBuffer.allocate(v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float x : v) {
            buf.putFloat(x);
        }
        return buf.array();
    }

    static float[] fromBytes(byte[] b) {
        if (b == null || b.length % 4 != 0) {
            return new float[0];
        }
        ByteBuffer buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        float[] out = new float[b.length / 4];
        for (int i = 0; i < out.length; i++) {
            out[i] = buf.getFloat();
        }
        return out;
    }
}
