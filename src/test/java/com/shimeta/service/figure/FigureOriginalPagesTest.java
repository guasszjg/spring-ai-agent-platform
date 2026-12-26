package com.shimeta.service.figure;

import com.shimeta.rag.parser.DocumentParsingService;
import com.shimeta.rag.parser.FigureExtractor;
import com.shimeta.rag.pipeline.ChunkSettings;
import com.shimeta.rag.pipeline.DocumentChunker;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 高精度关联计划「必须通过的原页用例」：数字标牌手册的封面和第 4、5、18、50、52、54 页截成一份 7 页 PDF，
 * 走真实的解析、分块、取图和按位置关联。夹具是客户手册，不进仓库：放在工作区
 * {@code 测试知识库文档/图文配图核对/数字标牌V7-原页用例.pdf}，或用 {@code -Dfigure.fixture=路径} 指定；找不到时跳过。
 * 夹具页码（0 起）：1 = 原第 4 页，2 = 第 5 页，3 = 第 18 页，4 = 第 50 页，5 = 第 52 页，6 = 第 54 页。
 */
class FigureOriginalPagesTest {

    private static List<FigureMatcher.ChunkText> chunks;
    private static List<FigureExtractor.ExtractedFigure> figures;
    private static FigureExtractor.Extraction extraction;

    private static Path fixture() {
        String name = "测试知识库文档/图文配图核对/数字标牌V7-原页用例.pdf";
        return Stream.of(System.getProperty("figure.fixture"), "../" + name, "H:/desk/guass_work/agent_platform/" + name)
                .filter(p -> p != null && !p.isBlank()).map(Paths::get).filter(Files::exists).findFirst().orElse(null);
    }

    @BeforeAll
    static void load() throws Exception {
        Path path = fixture();
        assumeTrue(path != null, "没有原页用例夹具，跳过");
        byte[] bytes = Files.readAllBytes(path);
        var parsed = new DocumentParsingService(null).parse(bytes, "数字标牌原页用例.pdf");
        DocumentChunker chunker = new DocumentChunker();
        var pieces = chunker.split(parsed.text(), ChunkSettings.defaults());
        var titles = chunker.contextTitles(parsed.text(), pieces, "数字标牌原页用例");
        List<String> pageTexts = new ArrayList<>();
        try (var doc = org.apache.pdfbox.Loader.loadPDF(bytes)) {
            var st = new org.apache.pdfbox.text.PDFTextStripper();
            st.setSortByPosition(true);
            for (int pg = 1; pg <= doc.getNumberOfPages(); pg++) {
                st.setStartPage(pg);
                st.setEndPage(pg);
                pageTexts.add(st.getText(doc).replaceAll("\\s+", ""));
            }
        }
        Integer[][] ranges = FigureMatcher.chunkPageRanges(pageTexts,
                pieces.stream().map(DocumentChunker.ParentChildPiece::childContent).toList());
        chunks = new ArrayList<>();
        for (int i = 0; i < pieces.size(); i++) {
            var p = pieces.get(i);
            chunks.add(new FigureMatcher.ChunkText("c" + i, p.parentChunkId(), i,
                    DocumentChunker.indexText(titles.get(i), p.childContent()), ranges[i][0], ranges[i][1]));
        }
        extraction = FigureExtractor.extract(bytes, "数字标牌原页用例.pdf", 300);
        figures = extraction.figures();
    }

    private static List<FigureExtractor.ExtractedFigure> onPage(int page) {
        return figures.stream().filter(f -> f.pageIndex() != null && f.pageIndex() == page)
                .sorted((a, b) -> Double.compare(a.posTop(), b.posTop())).toList();
    }

    private static String linked(FigureExtractor.ExtractedFigure f) {
        String id = FigureMatcher.decidePosition(f.anchorBefore(), f.anchorAfter(), null, chunks, f.pageIndex()).chunkId();
        assertNotNull(id, "第 " + f.pageIndex() + " 页的图没有按位置找到分块");
        return id;
    }

    private static String text(String chunkId) {
        return chunks.stream().filter(c -> c.id().equals(chunkId)).findFirst().orElseThrow().text().replaceAll("\\s+", "");
    }

    @Test
    void page4LoginScreenshotGoesToLoginSteps() {
        var login = onPage(1);
        assertEquals(1, login.size());
        String t = text(linked(login.get(0)));
        assertTrue(t.contains("点击登录"), t);
        assertFalse(t.contains("退出登录"), "登录截图不应带出系统退出：" + t);
    }

    @Test
    void page5AccountMenuContinuesLogoutFromPage4() {
        var p5 = onPage(2);
        assertEquals(2, p5.size());
        String t = text(linked(p5.get(0)));
        assertTrue(t.contains("退出登录"), t);
        assertFalse(t.contains("设备连接"), "账号菜单不应挂到下方的设备连接：" + t);
    }

    @Test
    void page5LoginManagementGoesToDeviceConnection() {
        String t = text(linked(onPage(2).get(1)));
        assertTrue(t.contains("登录管理") && t.contains("服务器IP"), t);
    }

    @Test
    void page18KeepsButtonsAndSeparatesPreviewFromSave() {
        var p18 = onPage(3);
        assertEquals(3, p18.size(), "预览按钮、预览效果图、保存按钮都要保留");
        String previewButton = linked(p18.get(0));
        String previewShot = linked(p18.get(1));
        String saveButton = linked(p18.get(2));
        assertTrue(text(previewButton).contains("预览"), text(previewButton));
        assertTrue(text(previewShot).contains("预览效果"), text(previewShot));
        assertTrue(text(saveButton).contains("保存：点击"), text(saveButton));
        assertNotEquals(previewShot, saveButton, "保存按钮不能和预览效果图挂在同一段");
    }

    @Test
    void repeatedImagesKeepEachOccurrence() {
        Map<String, List<FigureExtractor.ExtractedFigure>> bySha = figures.stream()
                .collect(Collectors.groupingBy(FigureExtractor.ExtractedFigure::sha256));
        // 第 4、50 页同一张图；第 5、54 页同一张图：各自保留页码和前后文字
        String sha4 = onPage(1).get(0).sha256();
        String sha5 = onPage(2).get(1).sha256();
        for (String sha : List.of(sha4, sha5)) {
            var all = bySha.get(sha);
            assertEquals(2, all.size(), "重复图片要保留每一处");
            assertNotEquals(all.get(0).pageIndex(), all.get(1).pageIndex());
            assertNotEquals(all.get(0).anchorBefore(), all.get(1).anchorBefore());
        }
        var first = bySha.get(sha5).stream().filter(f -> f.pageIndex() == 2).findFirst().orElseThrow();
        var second = bySha.get(sha5).stream().filter(f -> f.pageIndex() == 6).findFirst().orElseThrow();
        assertNotEquals(linked(first), linked(second), "第 54 页那一处不能固定指向第 5 页的分块");
    }

    @Test
    void samePageRepeatedIconsKeepTheirOwnPlace() {
        var p52 = onPage(5);
        var repeated = p52.stream().collect(Collectors.groupingBy(FigureExtractor.ExtractedFigure::sha256))
                .values().stream().filter(l -> l.size() >= 2).findFirst().orElseThrow();
        var a = repeated.get(0);
        var b = repeated.get(1);
        assertNotEquals(a.posTop(), b.posTop());
        assertNotEquals(a.anchorBefore(), b.anchorBefore());
        assertNotEquals(linked(a), linked(b), "同页重复小图按各自位置挂到不同步骤");
    }

    @Test
    void chunkPageRangesFollowReadingOrder() {
        // 封面之后的分块页码不倒退（目录或前文里的同名标题不抢先）
        int last = -1;
        for (var c : chunks) {
            if (c.pageIndex() == null) {
                continue;
            }
            assertTrue(c.pageIndex() >= last, c.id() + " 页码倒退");
            assertTrue(c.pageEnd() >= c.pageIndex());
            last = c.pageIndex();
        }
    }
}
