package com.shimeta.service.figure;

import com.shimeta.model.KnowledgeFigure;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FigureVisionReviewTest {

    @Test
    void parsesChoiceAndRejectsOutOfRange() {
        int[] out = {0};
        assertEquals("截图是节目编辑页面", FigureVisionReview.parse("{\"choice\": 2, \"reason\": \"截图是节目编辑页面\"}", 3, out));
        assertEquals(2, out[0]);
        // 包在 ```json 里、段号写成字符串也认
        FigureVisionReview.parse("```json\n{\"choice\":\"1\",\"reason\":\"登录页\"}\n```", 3, out);
        assertEquals(1, out[0]);
        // 段号不在候选里：当作都不像
        FigureVisionReview.parse("{\"choice\": 5, \"reason\": \"x\"}", 3, out);
        assertEquals(0, out[0]);
        assertEquals("回答格式不对", FigureVisionReview.parse("我觉得是第二段", 3, out));
        assertEquals(0, out[0]);
    }

    @Test
    void promptListsCandidatesWithTitles() {
        String p = FigureVisionReview.prompt(List.of("a", "b"), Map.of(
                "a", new String[]{"手册 › 节目列表", "选择节目后点击发布"},
                "b", new String[]{null, "x".repeat(400)}));
        assertTrue(p.contains("[1] （手册 › 节目列表）选择节目后点击发布"), p);
        assertTrue(p.contains("[2] " + "x".repeat(FigureVisionReview.SNIPPET_CHARS) + "…"), p);
        assertTrue(p.contains("\"choice\""));
    }

    @Test
    void candidatesAndReviewedMarkComeFromEvidence() {
        KnowledgeFigure f = new KnowledgeFigure();
        FigureEvidence.record(f, "BEFORE", FigureMatcher.REVIEW_SPLIT, List.of(
                new FigureMatcher.Candidate("c1", "BEFORE", null),
                new FigureMatcher.Candidate("c2", "AFTER", null),
                new FigureMatcher.Candidate("c1", "TEXT", 0.3),
                new FigureMatcher.Candidate("c3", "TEXT", 0.2),
                new FigureMatcher.Candidate("c4", "TEXT", 0.1)), List.of());
        assertEquals(List.of("c1", "c2", "c3"), FigureVisionReview.candidateIds(f));
        assertFalse(FigureVisionReview.reviewed(f));
        FigureEvidence.putValue(f, "vlmReview", Map.of("reason", "都不像"));
        assertTrue(FigureVisionReview.reviewed(f));
        // 重新比对写新的关联依据时，复核结论保留，不会重复调用模型
        FigureEvidence.record(f, "BEFORE", FigureMatcher.REVIEW_SPLIT, List.of(new FigureMatcher.Candidate("c1", "BEFORE", null)), List.of());
        assertTrue(FigureVisionReview.reviewed(f));
    }
}
