package com.shimeta.rag.parser;

import org.apache.poi.sl.usermodel.PictureData;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** M1b：PPTX 和 Markdown / HTML zip 包的图片提取与正文解析 */
class FigureExtractorM1bTest {

    private static byte[] png(int w, int h, Color color) throws Exception {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, w, h);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static byte[] zip(Map<String, byte[]> files) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (var e : files.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // ---------- PPTX ----------

    private static byte[] pptx() throws Exception {
        try (XMLSlideShow show = new XMLSlideShow(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            // 第 1 页：两张不同的图；第 2、3、4 页：同一张 Logo（装饰图）
            XSLFSlide s1 = show.createSlide();
            XSLFTextBox t1 = s1.createTextBox();
            t1.setAnchor(new Rectangle2D.Double(20, 20, 400, 40));
            t1.setText("设备接线说明");
            var a = show.addPicture(png(300, 200, Color.BLUE), PictureData.PictureType.PNG);
            var b = show.addPicture(png(260, 180, Color.RED), PictureData.PictureType.PNG);
            s1.createPicture(a).setAnchor(new Rectangle2D.Double(20, 80, 300, 200));
            s1.createPicture(b).setAnchor(new Rectangle2D.Double(340, 80, 260, 180));
            var logo = show.addPicture(png(80, 80, Color.GREEN), PictureData.PictureType.PNG);
            for (int i = 0; i < 3; i++) {
                XSLFSlide s = show.createSlide();
                XSLFTextBox t = s.createTextBox();
                t.setAnchor(new Rectangle2D.Double(20, 20, 400, 40));
                t.setText("第" + (i + 2) + "页内容文字");
                s.createPicture(logo).setAnchor(new Rectangle2D.Double(600, 10, 80, 80));
            }
            show.write(out);
            return out.toByteArray();
        }
    }

    @Test
    void pptxPicturesGetSlideNumberAndLogoIsDecorative() throws Exception {
        FigureExtractor.Extraction ex = FigureExtractor.extract(pptx(), "deck.pptx", 50);
        assertEquals(2, ex.figures().size());
        assertEquals(3, ex.decorative(), "三页都有的 Logo 是装饰图");
        assertEquals(0, ex.figures().get(0).pageIndex());
        assertEquals(0, ex.figures().get(1).pageIndex());
        // 没有标题占位符：用第一个文本框当标题；图注带页码标记
        assertEquals("【第 1 页】 设备接线说明", ex.figures().get(0).caption());
        assertEquals("设备接线说明", ex.figures().get(0).sectionTitle());
    }

    @Test
    void pptxTextIsParsedPerSlide() throws Exception {
        DocumentParsingService.ParseResult r = new DocumentParsingService(null).parse(pptx(), "deck.pptx");
        assertEquals("PPTX", r.format());
        assertTrue(r.text().contains("## 【第 1 页】 设备接线说明"), r.text());
        assertEquals(1, r.text().split("设备接线说明", -1).length - 1, "标题只出现在页标题里，不在正文里重复：" + r.text());
        assertTrue(r.text().contains("## 【第 4 页】 第4页内容文字"), r.text());
        assertEquals(4, r.metadata().get("slideCount"));
    }

    @Test
    void pptxAltTextAndChartSlides() throws Exception {
        byte[] bytes;
        try (XMLSlideShow show = new XMLSlideShow(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XSLFSlide s1 = show.createSlide();
            XSLFTextBox t1 = s1.createTextBox();
            t1.setAnchor(new Rectangle2D.Double(20, 20, 400, 40));
            t1.setText("背面接口");
            var pic = s1.createPicture(show.addPicture(png(300, 200, Color.BLUE), PictureData.PictureType.PNG));
            pic.setAnchor(new Rectangle2D.Double(20, 80, 300, 200));
            ((org.openxmlformats.schemas.presentationml.x2006.main.CTPicture) pic.getXmlObject())
                    .getNvPicPr().getCNvPr().setDescr("HDMI 和 USB 接口位置");
            XSLFSlide s2 = show.createSlide();
            XSLFTextBox t2 = s2.createTextBox();
            t2.setAnchor(new Rectangle2D.Double(20, 20, 400, 40));
            t2.setText("销量统计");
            org.apache.poi.xslf.usermodel.XSLFChart chart = show.createChart();
            var bottom = chart.createCategoryAxis(org.apache.poi.xddf.usermodel.chart.AxisPosition.BOTTOM);
            var left = chart.createValueAxis(org.apache.poi.xddf.usermodel.chart.AxisPosition.LEFT);
            var data = chart.createData(org.apache.poi.xddf.usermodel.chart.ChartTypes.BAR, bottom, left);
            data.addSeries(org.apache.poi.xddf.usermodel.chart.XDDFDataSourcesFactory.fromArray(new String[]{"一月", "二月"}),
                    org.apache.poi.xddf.usermodel.chart.XDDFDataSourcesFactory.fromArray(new Double[]{10.0, 20.0}));
            chart.plot(data);
            chart.setTitleText("月度销量");
            s2.addChart(chart, new Rectangle2D.Double(20, 80, 400, 300));
            show.write(out);
            bytes = out.toByteArray();
        }
        FigureExtractor.Extraction ex = FigureExtractor.extract(bytes, "deck.pptx", 50);
        var captions = ex.figures().stream().map(FigureExtractor.ExtractedFigure::caption).toList();
        // 替代文字接在页标记和标题后面
        assertTrue(captions.contains("【第 1 页】 背面接口 · HDMI 和 USB 接口位置"), captions.toString());
        // 有图表的页整页截图
        assertTrue(captions.contains("【第 2 页】 销量统计 · 整页截图"), captions.toString());
        // 图表里的字进正文
        DocumentParsingService.ParseResult r = new DocumentParsingService(null).parse(bytes, "deck.pptx");
        assertTrue(r.text().contains("图表：") && r.text().contains("月度销量"), r.text());
        // 图注按页标记和标题关联到本页
        var chunks = java.util.List.of(new com.shimeta.service.figure.FigureMatcher.ChunkText("c1", null, 0, "## 【第 1 页】 背面接口\n说明"),
                new com.shimeta.service.figure.FigureMatcher.ChunkText("c2", null, 1, "## 【第 2 页】 销量统计\n图表"));
        assertEquals(java.util.List.of("c1"), com.shimeta.service.figure.FigureMatcher.captionMatches("【第 1 页】 背面接口 · HDMI 和 USB 接口位置", chunks));
        assertEquals(java.util.List.of("c2"), com.shimeta.service.figure.FigureMatcher.captionMatches("【第 2 页】 销量统计 · 整页截图", chunks));
    }

    @Test
    void zipWithSeveralDocumentsKeepsAll() throws Exception {
        byte[] bytes = zip(new LinkedHashMap<>(Map.of(
                "安装.md", utf8("## 接线\n\n![电源接线示意图](img/a.png)\n"),
                "维护/清洁.md", utf8("## 清洁\n\n![滤网位置](b.png)\n"),
                "img/a.png", png(200, 120, Color.BLUE),
                "维护/b.png", png(180, 110, Color.RED))));
        DocumentParsingService.ParseResult r = new DocumentParsingService(null).parse(bytes, "docs.zip");
        assertTrue(r.text().contains("# 安装") && r.text().contains("# 清洁"), r.text());
        assertTrue(r.text().contains("电源接线示意图") && r.text().contains("滤网位置"), r.text());
        assertFalse(r.metadata().containsKey("zipIgnoredDocuments"));
        FigureExtractor.Extraction ex = FigureExtractor.extract(bytes, "docs.zip", 50);
        assertEquals(2, ex.figures().size());
        var sections = ex.figures().stream().map(FigureExtractor.ExtractedFigure::sectionTitle).toList();
        assertTrue(sections.contains("安装 › 接线") && sections.contains("清洁 › 清洁"), sections.toString());
    }

    // ---------- zip ----------

    @Test
    void markdownZipUsesAltAndNextLineCaption() throws Exception {
        String md = "# 安装\n\n## 接线\n\n![电源接线示意图](img/power.png)\n\n![](img/panel.png)\n图 2-1 面板按键\n\n"
                + "![外网图](https://example.com/a.png)\n\n![缺失](img/none.png)\n";
        byte[] bytes = zip(new LinkedHashMap<>(Map.of(
                "manual.md", utf8(md),
                "img/power.png", png(200, 120, Color.BLUE),
                "img/panel.png", png(180, 110, Color.RED))));
        FigureExtractor.Extraction ex = FigureExtractor.extract(bytes, "manual.zip", 50);
        assertEquals(2, ex.figures().size());
        var byCaption = ex.figures().stream().map(FigureExtractor.ExtractedFigure::caption).toList();
        assertTrue(byCaption.contains("电源接线示意图"), byCaption.toString());
        assertTrue(byCaption.contains("图 2-1 面板按键"), byCaption.toString());
        assertEquals("安装 › 接线", ex.figures().get(0).sectionTitle());

        DocumentParsingService.ParseResult r = new DocumentParsingService(null).parse(bytes, "manual.zip");
        assertEquals(2, ((Number) r.metadata().get("zipImageCount")).intValue());
        assertTrue(r.text().contains("电源接线示意图"), r.text());
        assertFalse(r.text().contains("img/power.png"), "包内图片语法已去掉：" + r.text());
        assertTrue(r.text().contains("https://example.com/a.png"), "外网图片保持原样：" + r.text());
    }

    @Test
    void htmlZipUsesFigcaptionAndRelativePath() throws Exception {
        String html = "<html><body><h1>手册</h1><h2>按键</h2>"
                + "<figure><img src=\"./pics/a.png\" alt=\"image1\"><figcaption>图 3 遥控器按键</figcaption></figure>"
                + "<p>正文</p><img src=\"pics/b.png\" alt=\"侧面接口\"></body></html>";
        byte[] bytes = zip(new LinkedHashMap<>(Map.of(
                "doc/index.html", utf8(html),
                "doc/pics/a.png", png(200, 120, Color.BLUE),
                "doc/pics/b.png", png(180, 110, Color.RED))));
        FigureExtractor.Extraction ex = FigureExtractor.extract(bytes, "pkg.zip", 50);
        assertEquals(2, ex.figures().size());
        assertEquals("图 3 遥控器按键", ex.figures().get(0).caption());
        assertEquals("侧面接口", ex.figures().get(1).caption());
        assertEquals("手册 › 按键", ex.figures().get(0).sectionTitle());

        DocumentParsingService.ParseResult r = new DocumentParsingService(null).parse(bytes, "pkg.zip");
        assertTrue(r.text().contains("侧面接口"), r.text());
        assertTrue(r.text().contains("图 3 遥控器按键"), r.text());
    }

    @Test
    void zipBlocksPathTraversalAndIgnoresOutsideReferences() throws Exception {
        byte[] bytes = zip(new LinkedHashMap<>(Map.of(
                "a.md", utf8("![x图](../evil.png)\n\n![y图](ok.png)"),
                "../evil.png", png(100, 100, Color.BLACK),
                "ok.png", png(100, 100, Color.BLUE))));
        FigureExtractor.Extraction ex = FigureExtractor.extract(bytes, "p.zip", 50);
        assertEquals(1, ex.figures().size());
        assertEquals("y图", ex.figures().get(0).caption());
        assertNull(ZipDocument.safeName("../evil.png"));
        assertNull(ZipDocument.safeName("/etc/passwd"));
        assertNull(ZipDocument.safeName("C:/x.png"));
        assertEquals("a/b.png", ZipDocument.safeName("a\\b.png"));
    }

    @Test
    void zipWithoutDocumentGivesHint() throws Exception {
        byte[] bytes = zip(Map.of("only.png", png(100, 100, Color.BLUE)));
        assertTrue(FigureExtractor.extract(bytes, "p.zip", 50).figures().isEmpty());
        DocumentParsingService.ParseResult r = new DocumentParsingService(null).parse(bytes, "p.zip");
        assertEquals("ZIP_NO_DOCUMENT", r.parserType());
    }

    @Test
    void supportsNewFormats() {
        assertTrue(FigureExtractor.supports("a.PPTX"));
        assertTrue(FigureExtractor.supports("a.zip"));
        assertFalse(FigureExtractor.supports("a.md"));
    }

    // ---------- review 修复 ----------

    private static byte[] zip(java.nio.charset.Charset names, Map<String, byte[]> files) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out, names)) {
            for (var e : files.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    @Test
    void gbkFileNamesAndGbkMarkdownAreReadable() throws Exception {
        java.nio.charset.Charset gbk = java.nio.charset.Charset.forName("GBK");
        byte[] bytes = zip(gbk, new LinkedHashMap<>(Map.of(
                "说明书/安装.md", "# 设备安装\n\n![电源接线图](图片/接线.png)\n".getBytes(gbk),
                "说明书/图片/接线.png", png(200, 120, Color.BLUE))));
        DocumentParsingService.ParseResult r = new DocumentParsingService(null).parse(bytes, "pkg.zip");
        assertTrue(r.text().contains("设备安装"), r.text());
        assertTrue(r.text().contains("电源接线图"), r.text());
        assertEquals("说明书/安装.md", r.metadata().get("zipMainDocument"));
        FigureExtractor.Extraction ex = FigureExtractor.extract(bytes, "pkg.zip", 50);
        assertEquals(1, ex.figures().size());
        assertEquals("电源接线图", ex.figures().get(0).caption());
    }

    @Test
    void brokenZipAndPptxAreNotIndexedAsText() {
        DocumentParsingService s = new DocumentParsingService(null);
        DocumentParsingService.ParseResult z = s.parse("PK\u0003\u0004 not really".getBytes(StandardCharsets.ISO_8859_1), "a.zip");
        assertTrue(Boolean.TRUE.equals(z.metadata().get("unreadable")), z.parserType());
        assertFalse(z.text().contains("PK"), z.text());
        DocumentParsingService.ParseResult p = s.parse(utf8("not a pptx"), "a.pptx");
        assertEquals("PPTX_UNREADABLE", p.parserType());
        assertTrue(p.text().startsWith("【PPT 无法读取】"), p.text());
    }

    @Test
    void skippedEntriesCountTowardsTotalSize() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            zos.putNextEntry(new ZipEntry("a.md"));
            zos.write(utf8("# x"));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("big.bin"));
            byte[] zeros = new byte[1 << 20];
            for (int i = 0; i < (ZipDocument.MAX_TOTAL_BYTES >> 20) + 2; i++) {
                zos.write(zeros);
            }
            zos.closeEntry();
        }
        DocumentParsingService.ParseResult r = new DocumentParsingService(null).parse(out.toByteArray(), "bomb.zip");
        assertEquals("ZIP_UNREADABLE", r.parserType());
        assertTrue(r.text().contains("解压后太大"), r.text());
        assertTrue(FigureExtractor.extract(out.toByteArray(), "bomb.zip", 50).figures().isEmpty());
    }

    @Test
    void codeFencesAreLeftAlone() throws Exception {
        String md = "# T\n\n```\n![示例](a.png)\n```\n\n![真实图片](a.png)\n";
        byte[] bytes = zip(new LinkedHashMap<>(Map.of("a.md", utf8(md), "a.png", png(100, 100, Color.BLUE))));
        DocumentParsingService.ParseResult r = new DocumentParsingService(null).parse(bytes, "f.zip");
        assertTrue(r.text().contains("![示例](a.png)"), "代码块原样保留：" + r.text());
        FigureExtractor.Extraction ex = FigureExtractor.extract(bytes, "f.zip", 50);
        assertEquals(1, ex.figures().size());
        assertEquals("真实图片", ex.figures().get(0).caption());
    }

    @Test
    void sameTitleOnTwoSlidesLinksEachPictureToItsOwnSlide() throws Exception {
        byte[] bytes;
        try (XMLSlideShow show = new XMLSlideShow(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int i = 0; i < 2; i++) {
                XSLFSlide s = show.createSlide();
                XSLFTextBox t = s.createTextBox();
                t.setAnchor(new Rectangle2D.Double(20, 20, 400, 40));
                t.setText("产品优势");
                var pic = show.addPicture(png(200 + i * 10, 120, i == 0 ? Color.BLUE : Color.RED), PictureData.PictureType.PNG);
                s.createPicture(pic).setAnchor(new Rectangle2D.Double(20, 80, 200, 120));
            }
            show.write(out);
            bytes = out.toByteArray();
        }
        FigureExtractor.Extraction ex = FigureExtractor.extract(bytes, "d.pptx", 50);
        assertEquals(2, ex.figures().size());
        var chunks = java.util.List.of(
                new com.shimeta.service.figure.FigureMatcher.ChunkText("c1", null, 0, "## 【第 1 页】 产品优势\n\n第一页正文"),
                new com.shimeta.service.figure.FigureMatcher.ChunkText("c2", null, 1, "## 【第 2 页】 产品优势\n\n第二页正文"));
        assertEquals(java.util.List.of("c1"),
                com.shimeta.service.figure.FigureMatcher.captionMatches(ex.figures().get(0).caption(), chunks));
        assertEquals(java.util.List.of("c2"),
                com.shimeta.service.figure.FigureMatcher.captionMatches(ex.figures().get(1).caption(), chunks));
    }
}