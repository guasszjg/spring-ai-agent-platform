package com.shimeta.service.figure;

import com.shimeta.model.KnowledgeFigure;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FigureOccurrenceKeysTest {

    private static KnowledgeFigure fig(String id, String sha) {
        KnowledgeFigure f = new KnowledgeFigure();
        f.setId(id);
        f.setSha256(sha);
        return f;
    }

    @Test
    void sameImageGetsOneKeyPerOccurrence() {
        // 同一张图出现两次（第 4、50 页）：人工决定按「第几次出现」还给同一处，不再只认第一次
        Map<String, String> keys = FigurePipeline.occurrenceKeys(List.of(fig("a", "s1"), fig("b", "s2"), fig("c", "s1")));
        assertEquals("s1#1", keys.get("a"));
        assertEquals("s2#1", keys.get("b"));
        assertEquals("s1#2", keys.get("c"));
    }
}
