package com.shimeta.service.tool;

import com.shimeta.model.EmbeddingConfig;

import java.util.HashMap;
import java.util.Map;

/**
 * 一次对话请求内的文本向量复用：FAQ 直答、工具选择、知识库检索、语义缓存对同一段文字、同一个向量模型只请求一次。
 * 只在 {@link #begin()} 和 {@link #end()} 之间生效（对话请求）；建索引、后台任务不经过这里，不会缓存。
 * 键 = 向量配置 ID | 模型名 | 维度 + 原文（不做任何改写，改写过的问题是另一段文字）。
 */
public final class RequestVectorCache {

    private static final ThreadLocal<Map<String, float[]>> CACHE = new ThreadLocal<>();
    private static final ThreadLocal<int[]> HITS = new ThreadLocal<>();

    private RequestVectorCache() {
    }

    /** 开始一次请求；已经开始过（嵌套调用）时返回 false，调用方不要 end */
    public static boolean begin() {
        if (CACHE.get() != null) {
            return false;
        }
        CACHE.set(new HashMap<>());
        HITS.set(new int[1]);
        return true;
    }

    public static void end() {
        CACHE.remove();
        HITS.remove();
    }

    public static boolean active() {
        return CACHE.get() != null;
    }

    public static String modelKey(EmbeddingConfig c) {
        return c == null ? null : c.getId() + "|" + c.getModelName() + "|" + c.getDimension();
    }

    public static float[] get(String modelKey, String text) {
        Map<String, float[]> m = CACHE.get();
        if (m == null || modelKey == null || text == null) {
            return null;
        }
        float[] v = m.get(modelKey + "\u0001" + text);
        if (v != null) {
            HITS.get()[0]++;
        }
        return v;
    }

    public static void put(String modelKey, String text, float[] vector) {
        Map<String, float[]> m = CACHE.get();
        if (m != null && modelKey != null && text != null && vector != null && vector.length > 0 && m.size() < 64) {
            m.put(modelKey + "\u0001" + text, vector);
        }
    }

    /** 本次请求复用了几次 */
    public static int hits() {
        int[] h = HITS.get();
        return h == null ? 0 : h[0];
    }
}
