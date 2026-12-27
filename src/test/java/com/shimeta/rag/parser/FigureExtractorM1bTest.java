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
        assertEquals(3, ex.decorative() + 0 * ex.tooSmall(), "三页都有的 Logo 是装饰图");
        assertEquals(0, ex.figures().get(0).pageIndex());
        assertEquals(0, ex.figures().get(1).pageIndex());
    }

    @Test
    void pptxTextIsParsedPerSlide() throws Exception {
        DocumentParsingService.ParseResult r = new DocumentParsingService(null).parse(pptx(), "deck.pptx");
        assertEquals("PPTX", r.format());
        assertTrue(r.text().contains("## 第 1 页"), r.text());
        assertTrue(r.text().contains("设备接线说明"), r.text());
        assertTrue(r.text().contains("## 第 4 页"), r.text());
        assertEquals(4, r.metadata().get("slideCount"));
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
}
