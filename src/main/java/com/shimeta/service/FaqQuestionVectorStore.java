package com.shimeta.service;

import com.shimeta.model.FaqQuestionVector;
import com.shimeta.repository.FaqQuestionVectorRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * FAQ 直答问题向量的持久化（v2.1.0 B）。按内容寻址：id = sha256(知识库 | 模型指纹 | 问题文本)。
 * <ul>
 *   <li>正常重启：按知识库和模型指纹整批读回，不再向模型重新提交 FAQ 问题。</li>
 *   <li>改问法、增删别名：新文本产生新 id，只算变化的那几条；写回不会覆盖别的问法。</li>
 *   <li>改答案、媒体、分类：问题文本没变，向量不动。</li>
 *   <li>换模型：指纹不同，新旧向量各自独立，不会混用。</li>
 * </ul>
 */
@Component
public class FaqQuestionVectorStore implements FaqDirectAnswerService.VectorStore {

    private static final Logger log = LoggerFactory.getLogger(FaqQuestionVectorStore.class);
    private static final int DELETE_BATCH = 500;

    private final FaqQuestionVectorRepository repository;

    public FaqQuestionVectorStore(FaqQuestionVectorRepository repository) {
        this.repository = repository;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, float[]> load(String knowledgeBaseId, String modelFp) {
        Map<String, float[]> out = new ConcurrentHashMap<>();
        for (FaqQuestionVector v : repository.findByKnowledgeBaseIdAndModelFp(knowledgeBaseId, modelFp)) {
            float[] vec = fromBytes(v.getVector());
            if (vec.length > 0) {
                out.put(v.getId(), vec);
            }
        }
        return out;
    }

    @Override
    @Transactional
    public void save(String knowledgeBaseId, String modelFp, Map<String, float[]> vectors) {
        if (vectors.isEmpty()) {
            return;
        }
        List<FaqQuestionVector> rows = new ArrayList<>(vectors.size());
        vectors.forEach((id, vec) -> rows.add(new FaqQuestionVector(id, knowledgeBaseId, modelFp, vec.length, toBytes(vec))));
        repository.saveAll(rows);
    }

    @Override
    @Transactional
    public int prune(String knowledgeBaseId, Set<String> liveIds) {
        List<String> stale = repository.findIdsByKnowledgeBaseId(knowledgeBaseId).stream()
                .filter(id -> !liveIds.contains(id)).toList();
        for (int i = 0; i < stale.size(); i += DELETE_BATCH) {
            repository.deleteAllByIdInBatch(stale.subList(i, Math.min(stale.size(), i + DELETE_BATCH)));
        }
        if (!stale.isEmpty()) {
            log.info("FAQ 直答：清理知识库 {} 不再使用的 {} 条问题向量", knowledgeBaseId, stale.size());
        }
        return stale.size();
    }

    /** 问题向量的 id：同一知识库、同一模型、同一问题文本只存一份 */
    static String vectorId(String knowledgeBaseId, String modelFp, String text) {
        return sha256(knowledgeBaseId + "|" + modelFp + "|" + text);
    }

    static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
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
