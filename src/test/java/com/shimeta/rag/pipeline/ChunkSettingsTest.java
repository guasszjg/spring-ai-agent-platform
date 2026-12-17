package com.shimeta.rag.pipeline;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChunkSettingsTest {

    private final DocumentChunker chunker = new DocumentChunker();

    private static String longText() {
        StringBuilder sb = new StringBuilder();
        for (int s = 1; s <= 6; s++) {
            sb.append("## 第").append(s).append("节\n");
            for (int i = 0; i < 12; i++) {
                sb.append("这是第").append(s).append("节的第").append(i).append("段内容，介绍商场的服务和设施，便于测试分块。\n");
            }
        }
        return sb.toString();
    }

    @Test
    void emptyOrDefaultMeansNull() {
        assertNull(ChunkSettings.parse(null));
        assertNull(ChunkSettings.parse(" "));
        assertNull(ChunkSettings.parse("default"));
        assertNull(ChunkSettings.parse(ChunkSettings.defaults().toJson()));
    }

    @Test
    void parsesAndValidates() {
        ChunkSettings s = ChunkSettings.parse("{\"mode\":\"flat\",\"childSize\":\"600\",\"childOverlap\":50,\"splitThreshold\":1000}");
        assertNotNull(s);
        assertTrue(s.flat());
        assertEquals(600, s.childSize());
        assertEquals(s, ChunkSettings.stored(s.toJson()));
        assertThrows(IllegalArgumentException.class, () -> ChunkSettings.parse("{\"childSize\":50}"));
        assertThrows(IllegalArgumentException.class, () -> ChunkSettings.parse("{\"childSize\":400,\"childOverlap\":300}"));
        assertThrows(IllegalArgumentException.class, () -> ChunkSettings.parse("{\"parentSize\":400,\"childSize\":500}"));
        assertThrows(IllegalArgumentException.class, () -> ChunkSettings.parse("{\"mode\":\"QA\"}"));
        assertThrows(IllegalArgumentException.class, () -> ChunkSettings.parse("not json"));
        assertEquals(ChunkSettings.defaults(), ChunkSettings.stored("broken"));
    }

    @Test
    void defaultSettingsMatchLegacySplit() {
        String text = longText();
        var legacy = chunker.splitParentChild(text);
        var now = chunker.split(text, ChunkSettings.defaults());
        assertEquals(legacy.size(), now.size());
        for (int i = 0; i < legacy.size(); i++) {
            assertEquals(legacy.get(i).childContent(), now.get(i).childContent());
            assertEquals(legacy.get(i).parentContent(), now.get(i).parentContent());
        }
    }

    @Test
    void customSizesChangeChunking() {
        String text = longText();
        int defaultCount = chunker.split(text, null).size();
        var small = chunker.split(text, new ChunkSettings(ChunkSettings.PARENT_CHILD, 450, 150, 20, 600, 50));
        assertTrue(small.size() > defaultCount);
        assertTrue(small.stream().allMatch(p -> p.childContent().length() <= 150 + 150));

        List<DocumentChunker.ParentChildPiece> flat = chunker.split(text, new ChunkSettings(ChunkSettings.FLAT, 450, 800, 0, 1200, 150));
        assertFalse(flat.isEmpty());
        assertTrue(flat.stream().allMatch(p -> p.parentChunkId() == null && p.childContent().equals(p.parentContent())));

        var whole = chunker.split(text, new ChunkSettings(ChunkSettings.PARENT_CHILD, 5000, 350, 60, 1200, 150));
        assertEquals(1, whole.size(), "原文短于分块条件时整篇一块");
    }
}
