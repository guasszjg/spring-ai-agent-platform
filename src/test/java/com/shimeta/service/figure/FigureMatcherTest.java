package com.shimeta.service.figure;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FigureMatcherTest {

    private static FigureMatcher.ChunkText chunk(String id, int index, String text) {
        return new FigureMatcher.ChunkText(id, null, index, text);
    }

    @Test
    void figureNumberNormalizesSeparators() {
        assertEquals("3-2", FigureMatcher.figureNumber("图 3-2 电源接线示意图").orElseThrow());
        assertEquals("3-1", FigureMatcher.figureNumber("图3.1：接口说明").orElseThrow());
        assertEquals("2", FigureMatcher.figureNumber("Figure 2. Board").orElseThrow());
        assertTrue(FigureMatcher.figureNumber("如下图所示").isEmpty());
    }

    @Test
    void captionMatchesSentenceOrFigureReference() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                chunk("a", 0, "接线前先断电。接线方式见图 3-2。"),
                chunk("b", 5, "图 3-20 是另一张图"),
                chunk("c", 9, "附录：图 3-2 电源接线示意图"));
        assertEquals(List.of("a", "c"), FigureMatcher.captionMatches("图 3-2 电源接线示意图", chunks));
    }

    @Test
    void recognizedTextLinksOnlyWhenClearlyBest() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                chunk("a", 0, "网络设置：打开设置页面，选择以太网，填写静态 IP 地址和子网掩码"),
                chunk("b", 5, "音量调节：在播放页面拖动音量滑块"),
                chunk("c", 10, "节目发布：选择节目后点击发布按钮，等待终端下载完成"));
        FigureMatcher.MatchResult m = FigureMatcher.matchRecognized("以太网 静态IP 子网掩码 网关 DNS", null, chunks, 0.35, 1.3);
        assertTrue(m.matched());
        assertEquals("a", m.linked().get(0).chunkId());
    }

    @Test
    void ambiguousTextDoesNotLink() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                chunk("a", 0, "HDMI IN 接口和 DCIN 电源接口位于背面"),
                chunk("b", 6, "HDMI IN 接口支持 4K 输入，DCIN 接口输入 12V"),
                chunk("c", 12, "系统升级：插入 U 盘后选择升级包"));
        FigureMatcher.MatchResult m = FigureMatcher.matchRecognized("HDMI IN DCIN 接口", null, chunks, 0.35, 1.3);
        assertFalse(m.matched());
        assertEquals("NO_MATCH", m.reason());
    }

    @Test
    void tooLittleTextIsNoText() {
        List<FigureMatcher.ChunkText> chunks = List.of(chunk("a", 0, "设备安装说明"), chunk("b", 3, "系统设置"));
        FigureMatcher.MatchResult m = FigureMatcher.matchRecognized("A 1 2", null, chunks, 0.35, 1.3);
        assertFalse(m.matched());
        assertEquals("NO_TEXT", m.reason());
    }

    @Test
    void adjacentChunksCountAsSamePlace() {
        List<FigureMatcher.ChunkText> chunks = List.of(
                chunk("a", 0, "以太网设置 静态 IP 子网掩码"),
                chunk("b", 1, "以太网设置 静态 IP 网关"),
                chunk("c", 8, "音量调节 播放页面"));
        FigureMatcher.MatchResult m = FigureMatcher.matchRecognized("以太网 静态 IP 子网掩码 网关", null, chunks, 0.35, 1.3);
        assertTrue(m.matched());
    }
}
