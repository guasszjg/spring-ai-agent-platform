package com.shimeta.rag.pipeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 文档分块设置。上传时可选「默认」或「自定义」，按文档保存，重建索引时沿用。
 *
 * @param mode           PARENT_CHILD：子块检索、父块交给模型；FLAT：一块既检索也交给模型
 * @param splitThreshold 原文不超过这个长度时整篇作为一块
 * @param childSize      父子分块的子块大小，或普通分块的块大小
 */
public record ChunkSettings(String mode, int splitThreshold, int childSize, int childOverlap,
                            int parentSize, int parentOverlap, boolean pdfOcr) {

    /** pdfOcr：PDF 不读文字层，每页转成图片后 OCR（扫描件、文字层乱码或版面复杂的 PDF 用） */
    public ChunkSettings(String mode, int splitThreshold, int childSize, int childOverlap, int parentSize, int parentOverlap) {
        this(mode, splitThreshold, childSize, childOverlap, parentSize, parentOverlap, false);
    }

    public static final String PARENT_CHILD = "PARENT_CHILD";
    public static final String FLAT = "FLAT";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static ChunkSettings defaults() {
        return new ChunkSettings(PARENT_CHILD, DocumentChunker.DEFAULT_CHILD_CHUNK_SIZE + 100,
                DocumentChunker.DEFAULT_CHILD_CHUNK_SIZE, DocumentChunker.DEFAULT_CHILD_CHUNK_OVERLAP,
                DocumentChunker.DEFAULT_PARENT_CHUNK_SIZE, DocumentChunker.DEFAULT_PARENT_CHUNK_OVERLAP);
    }

    public boolean flat() {
        return FLAT.equals(mode);
    }

    public boolean isDefault() {
        return equals(defaults());
    }

    /** 分块参数本身是否自定义（不算强制 OCR） */
    public boolean customChunking() {
        return !new ChunkSettings(mode, splitThreshold, childSize, childOverlap, parentSize, parentOverlap).equals(defaults());
    }

    /** 读取并校验用户提交的设置；空表示默认（返回 null）。不合法时抛 IllegalArgumentException */
    public static ChunkSettings parse(String json) {
        if (json == null || json.isBlank() || "default".equalsIgnoreCase(json.strip())) {
            return null;
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("分块设置格式不正确");
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("分块设置格式不正确");
        }
        ChunkSettings d = defaults();
        String mode = node.path("mode").asText(d.mode()).strip().toUpperCase(Locale.ROOT);
        if (!PARENT_CHILD.equals(mode) && !FLAT.equals(mode)) {
            throw new IllegalArgumentException("分块方式只能是父子分块或普通分块");
        }
        ChunkSettings s = new ChunkSettings(mode,
                intOf(node, "splitThreshold", d.splitThreshold()),
                intOf(node, "childSize", d.childSize()),
                intOf(node, "childOverlap", d.childOverlap()),
                intOf(node, "parentSize", d.parentSize()),
                intOf(node, "parentOverlap", d.parentOverlap()),
                node.path("pdfOcr").asBoolean(false));
        s.validate();
        return s.isDefault() ? null : s;
    }

    /** 读取已保存的设置；损坏或为空时用默认 */
    public static ChunkSettings stored(String json) {
        try {
            ChunkSettings s = parse(json);
            return s != null ? s : defaults();
        } catch (IllegalArgumentException e) {
            return defaults();
        }
    }

    public void validate() {
        String label = flat() ? "分块大小" : "子块大小";
        range(splitThreshold, 0, 5000, "分块条件（原文长度）");
        range(childSize, 100, 2000, label);
        range(childOverlap, 0, childSize / 2, label.replace("大小", "重叠长度") + "（不超过" + label + "的一半）");
        if (!flat()) {
            range(parentSize, 300, 6000, "父块大小");
            if (parentSize <= childSize) {
                throw new IllegalArgumentException("父块大小需要大于子块大小");
            }
            range(parentOverlap, 0, parentSize / 2, "父块重叠长度（不超过父块大小的一半）");
        }
    }

    public String toJson() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("mode", mode);
        map.put("splitThreshold", splitThreshold);
        map.put("childSize", childSize);
        map.put("childOverlap", childOverlap);
        if (!flat()) {
            map.put("parentSize", parentSize);
            map.put("parentOverlap", parentOverlap);
        }
        if (pdfOcr) {
            map.put("pdfOcr", true);
        }
        try {
            return MAPPER.writeValueAsString(map);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static int intOf(JsonNode node, String field, int fallback) {
        JsonNode v = node.get(field);
        if (v == null || v.isNull() || (v.isTextual() && v.asText().isBlank())) {
            return fallback;
        }
        if (!v.canConvertToInt() && !(v.isTextual() && v.asText().strip().matches("\\d{1,6}"))) {
            throw new IllegalArgumentException("分块设置「" + field + "」需要是整数");
        }
        return v.isTextual() ? Integer.parseInt(v.asText().strip()) : v.asInt();
    }

    private static void range(int value, int min, int max, String name) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + "需在 " + min + "～" + max + " 之间，当前 " + value);
        }
    }
}
