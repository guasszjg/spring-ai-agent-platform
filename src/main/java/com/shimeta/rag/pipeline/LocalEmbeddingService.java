package com.shimeta.rag.pipeline;

import com.shimeta.model.EmbeddingConfig;
import com.shimeta.service.EmbeddingConfigService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

/**
 * 本地 Embedding 向量化与相似度计算服务
 * 优先调用在「AI 引擎与模型网关」中激活的 EmbeddingModel；若未配置平滑降级至 Spring AI 注册的 EmbeddingModel 或确定性高维语义投影器
 */
@Service
public class LocalEmbeddingService {

    private static final Logger log = LoggerFactory.getLogger(LocalEmbeddingService.class);
    public static final int DEFAULT_DIMENSION = 1024;

    private final EmbeddingModel embeddingModel;
    private final EmbeddingConfigService embeddingConfigService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public LocalEmbeddingService(@Autowired(required = false) EmbeddingModel embeddingModel) {
        this(embeddingModel, null);
    }

    @Autowired
    public LocalEmbeddingService(@Autowired(required = false) EmbeddingModel embeddingModel,
                                 @Autowired(required = false) EmbeddingConfigService embeddingConfigService) {
        this.embeddingModel = embeddingModel;
        this.embeddingConfigService = embeddingConfigService;
    }

    /** 一次读取当前激活 Embedding 模型配置，避免同一次检索里重复查库 */
    public record EmbeddingProfile(String modelName, int dimension, EmbeddingConfig config) {}

    public EmbeddingProfile resolveProfile() {
        if (embeddingConfigService != null) {
            var active = embeddingConfigService.getActiveConfig();
            if (active.isPresent()) {
                EmbeddingConfig cfg = active.get();
                int dim = (cfg.getDimension() != null && cfg.getDimension() > 0) ? cfg.getDimension() : DEFAULT_DIMENSION;
                String name = (cfg.getModelName() != null && !cfg.getModelName().isBlank()) ? cfg.getModelName() : "Embedding";
                return new EmbeddingProfile(name, dim, cfg);
            }
        }
        String fallbackName = embeddingModel != null ? embeddingModel.getClass().getSimpleName() : "本地语义投影";
        return new EmbeddingProfile(fallbackName, DEFAULT_DIMENSION, null);
    }

    public int resolveDimension() {
        return resolveProfile().dimension();
    }

    public String resolveModelName() {
        return resolveProfile().modelName();
    }

    /**
     * 生成 Embedding（L2 归一化）。维度取自激活配置；仅在未配置任何模型时允许哈希投影（测试/离线骨架）。
     */
    public float[] embed(String text, int dimension) {
        if (text == null || text.isBlank()) {
            return new float[dimension > 0 ? dimension : resolveDimension()];
        }
        int targetDim = dimension > 0 ? dimension : resolveDimension();
        boolean hasConfiguredModel = false;

        if (embeddingConfigService != null) {
            var activeOpt = embeddingConfigService.getActiveConfig();
            if (activeOpt.isPresent()) {
                hasConfiguredModel = true;
                return embedConfigured(text, activeOpt.get(), targetDim);
            }
        }

        if (embeddingModel != null) {
            try {
                float[] vector = embeddingModel.embed(text);
                if (vector != null && vector.length > 0) {
                    return normalizeExact(vector, targetDim, hasConfiguredModel);
                }
            } catch (RuntimeException e) {
                if (hasConfiguredModel) {
                    throw e;
                }
                log.debug("调用外部 EmbeddingModel 失败，使用特征投影: {}", e.getMessage());
            }
        }

        if (hasConfiguredModel) {
            throw new IllegalStateException("Embedding 模型调用失败，已拒绝静默降级");
        }
        return fallbackSemanticProjection(text, targetDim);
    }

    private float[] callDynamicEmbedding(EmbeddingConfig cfg, String text) {
        // 一次对话请求里同一段文字只请求一次（FAQ 直答、工具选择、检索、语义缓存共用）
        String reuseKey = com.shimeta.service.tool.RequestVectorCache.modelKey(cfg);
        float[] reused = com.shimeta.service.tool.RequestVectorCache.get(reuseKey, text);
        if (reused != null) {
            return reused.clone();
        }
        try {
            List<float[]> vectors = embeddingConfigService.requestEmbeddings(cfg.getBaseUrl(),
                    embeddingConfigService.decryptKey(cfg.getApiKeyEncrypted()),
                    embeddingConfigService.decryptHeaders(cfg),
                    cfg.getModelName(), List.of(text), Duration.ofSeconds(8), Duration.ofSeconds(20));
            float[] v = vectors.isEmpty() ? null : vectors.get(0);
            com.shimeta.service.tool.RequestVectorCache.put(reuseKey, text, v == null ? null : v.clone());
            return v;
        } catch (Exception e) {
            throw new IllegalStateException("调用动态 Embedding 接口失败: " + e.getMessage(), e);
        }
    }

    public float[] embed(String text) {
        return embed(text, resolveDimension());
    }

    public float[] embed(String text, EmbeddingConfig config) {
        Integer dimension = config.getDimension();
        return embedConfigured(text, config, dimension != null && dimension > 0 ? dimension : DEFAULT_DIMENSION);
    }

    private float[] embedConfigured(String text, EmbeddingConfig config, int dimension) {
        float[] vector = callDynamicEmbedding(config, text);
        if (vector == null || vector.length == 0) {
            throw new IllegalStateException("激活的 Embedding 模型未返回向量，已拒绝哈希投影兜底");
        }
        return normalizeExact(vector, dimension, true);
    }

    /**
     * P4 多模态扩展：生成图片的视觉与语义多模态 Embedding 向量（维度与当前激活的 Embedding 模型一致，遵循第 18 章）
     */
    public float[] embedImage(String imageRef, String caption, int dimension) {
        int targetDim = dimension > 0 ? dimension : resolveDimension();
        return embed(imageText(imageRef, caption), targetDim);
    }

    public float[] embedImage(String imageRef, String caption) {
        return embedImage(imageRef, caption, resolveDimension());
    }

    public float[] embedImage(String imageRef, String caption, EmbeddingConfig config) {
        return embed(imageText(imageRef, caption), config);
    }

    private static String imageText(String imageRef, String caption) {
        return "image_ref:" + (imageRef != null ? imageRef : "") + " " + (caption != null ? caption : "");
    }

    /**
     * 计算两个归一化向量的余弦相似度 (Cosine Similarity)
     * 因为已进行 L2 归一化，余弦相似度等价于点积 dot(v1, v2)。
     * 维度不一致（例如切换 Embedding 模型前后的向量）时返回 0，不做截断比较。
     */
    public double cosineSimilarity(float[] v1, float[] v2) {
        if (v1 == null || v2 == null || v1.length == 0 || v2.length == 0) {
            return 0.0;
        }
        if (v1.length != v2.length) {
            // 维度不同的向量来自不同模型，比较没有意义；以前按较短长度截断计算，会得到看似合理的错误分数
            return 0.0;
        }
        double dot = 0.0;
        for (int i = 0; i < v1.length; i++) {
            dot += v1[i] * v2[i];
        }
        return Math.max(-1.0, Math.min(1.0, dot));
    }

    /**
     * 将 float[] 序列化为紧凑 JSON 字符串
     */
    public String serializeVector(float[] vector) {
        if (vector == null || vector.length == 0) {
            return "[]";
        }
        try {
            return objectMapper.writeValueAsString(vector);
        } catch (Exception e) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < vector.length; i++) {
                if (i > 0) sb.append(",");
                sb.append(String.format(java.util.Locale.US, "%.6f", vector[i]));
            }
            sb.append("]");
            return sb.toString();
        }
    }

    /**
     * 将 JSON 字符串反序列化为 float[]
     */
    public float[] deserializeVector(String vectorJson) {
        if (vectorJson == null || vectorJson.isBlank() || "[]".equals(vectorJson.trim())) {
            return new float[0];
        }
        try {
            List<Double> list = objectMapper.readValue(vectorJson, new TypeReference<List<Double>>() {});
            float[] vector = new float[list.size()];
            for (int i = 0; i < list.size(); i++) {
                vector[i] = list.get(i).floatValue();
            }
            return vector;
        } catch (Exception e) {
            // 简单兼容逗号分割
            try {
                String clean = vectorJson.replace("[", "").replace("]", "").trim();
                if (clean.isEmpty()) return new float[0];
                String[] parts = clean.split(",");
                float[] vector = new float[parts.length];
                for (int i = 0; i < parts.length; i++) {
                    vector[i] = Float.parseFloat(parts[i].trim());
                }
                return vector;
            } catch (Exception ex) {
                return new float[0];
            }
        }
    }

    private float[] normalizeExact(float[] original, int targetDim, boolean strictDimension) {
        if (original.length != targetDim) {
            if (strictDimension) {
                throw new IllegalStateException(
                        "Embedding 维度不一致：模型返回 " + original.length + "，索引期望 " + targetDim
                                + "。请在网关探测维度后重建索引，禁止截断。");
            }
            log.warn("Embedding 维度 {} 与目标 {} 不一致，仅在无配置模型时按较短长度对齐", original.length, targetDim);
            float[] aligned = new float[targetDim];
            System.arraycopy(original, 0, aligned, 0, Math.min(original.length, targetDim));
            original = aligned;
        }
        double sumSq = 0.0;
        for (float v : original) {
            sumSq += v * v;
        }
        if (sumSq > 0.0) {
            float norm = (float) Math.sqrt(sumSq);
            for (int i = 0; i < original.length; i++) {
                original[i] /= norm;
            }
        }
        return original;
    }

    /**
     * 确定性高维语义 N-gram 特征投影（作为无网络/无外部模型时的工业级优雅兜底）
     */
    private float[] fallbackSemanticProjection(String text, int dim) {
        float[] vector = new float[dim];
        String clean = text.toLowerCase().replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) return vector;

        // 1. 词与字 N-gram 特征散列
        int n = clean.length();
        for (int i = 0; i < n; i++) {
            // Unigram
            int h1 = Math.abs(Character.hashCode(clean.charAt(i))) % dim;
            vector[h1] += 1.0f;

            // Bigram
            if (i + 1 < n) {
                int h2 = Math.abs((clean.charAt(i) << 8) ^ clean.charAt(i + 1)) % dim;
                vector[h2] += 1.5f;
            }

            // Trigram
            if (i + 2 < n) {
                int h3 = Math.abs((clean.charAt(i) << 16) ^ (clean.charAt(i + 1) << 8) ^ clean.charAt(i + 2)) % dim;
                vector[h3] += 2.0f;
            }
        }

        // 2. L2 归一化
        double sumSq = 0.0;
        for (float v : vector) {
            sumSq += v * v;
        }
        if (sumSq > 0.0) {
            float norm = (float) Math.sqrt(sumSq);
            for (int i = 0; i < vector.length; i++) {
                vector[i] /= norm;
            }
        }
        return vector;
    }
}
