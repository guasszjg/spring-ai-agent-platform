package com.shimeta.rag.parser;

import org.apache.poi.util.Units;
import org.apache.poi.xwpf.usermodel.Document;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FigureExtractorTest {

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

    private static void picture(XWPFDocument doc, byte[] data, int w, int h) throws Exception {
        doc.createParagraph().createRun().addPicture(new ByteArrayInputStream(data), Document.PICTURE_TYPE_PNG, "p.png",
                Units.toEMU(w), Units.toEMU(h));
    }

    @Test
    void docxPicturesWithCaptionAndSection() throws Exception {
        byte[] bytes;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XWPFParagraph h = doc.createParagraph();
            h.getCTP().addNewPPr().addNewOutlineLvl().setVal(java.math.BigInteger.ZERO);
            h.createRun().setText("第一章 安装");
            doc.createParagraph().createRun().setText("按下面的图接线。");
            picture(doc, png(200, 120, Color.BLUE), 200, 120);
            doc.createParagraph().createRun().setText("图 1-1 电源接线示意图");
            picture(doc, png(160, 100, Color.RED), 160, 100);
            doc.createParagraph().createRun().setText("如下图所示");
            picture(doc, png(10, 10, Color.GREEN), 10, 10);
            doc.write(out);
            bytes = out.toByteArray();
        }
        FigureExtractor.Extraction ex = FigureExtractor.extract(bytes, "manual.docx", 50);
        assertEquals(2, ex.figures().size());
        assertEquals(1, ex.tooSmall());
        FigureExtractor.ExtractedFigure first = ex.figures().get(0);
        assertEquals("图 1-1 电源接线示意图", first.caption());
        assertEquals("第一章 安装", first.sectionTitle());
        assertEquals("image/png", first.mimeType());
        assertEquals(200, first.width());
        // 「如下图所示」不算图注
        assertNull(ex.figures().get(1).caption());
    }

    @Test
    void docxRecordsTextBeforeAndAfter() throws Exception {
        byte[] bytes;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("第一步：打开浏览器输入服务器地址。");
            picture(doc, png(200, 120, Color.BLUE), 200, 120);
            doc.createParagraph().createRun().setText("第二步：输入用户名和密码。");
            doc.write(out);
            bytes = out.toByteArray();
        }
        FigureExtractor.ExtractedFigure f = FigureExtractor.extract(bytes, "a.docx", 10).figures().get(0);
        assertEquals("第一步：打开浏览器输入服务器地址。", f.anchorBefore());
        assertEquals("第二步：输入用户名和密码。", f.anchorAfter());
    }

    @Test
    void docxInlineButtonKeepsSentenceAroundIt() throws Exception {
        byte[] bytes;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.createParagraph().createRun().setText("节目制作完成后：");
            XWPFParagraph p = doc.createParagraph();
            p.createRun().setText("点击");
            p.createRun().addPicture(new ByteArrayInputStream(png(60, 30, Color.GREEN)), Document.PICTURE_TYPE_PNG, "b.png",
                    Units.toEMU(60), Units.toEMU(30));
            p.createRun().setText("按钮即可保存节目。");
            doc.createParagraph().createRun().setText("一键发布：选择设备后下发。");
            doc.write(out);
            bytes = out.toByteArray();
        }
        FigureExtractor.ExtractedFigure f = FigureExtractor.extract(bytes, "a.docx", 10).figures().get(0);
        // 同一段里图前的字算紧前、图后的字算紧后，不再整段丢掉
        assertEquals("节目制作完成后：点击", f.anchorBefore());
        assertEquals("按钮即可保存节目。一键发布：选择设备后下发。", f.anchorAfter());
    }

    @Test
    void sameImageTwiceKeptAsTwoOccurrences() throws Exception {
        byte[] bytes;
        byte[] img = png(120, 120, Color.ORANGE);
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            picture(doc, img, 120, 120);
            picture(doc, img, 120, 120);
            doc.write(out);
            bytes = out.toByteArray();
        }
        // 同一张图出现两次：每次出现都保留，sha256 相同（文件和识别结果复用）
        var figures = FigureExtractor.extract(bytes, "a.docx", 50).figures();
        assertEquals(2, figures.size());
        assertEquals(figures.get(0).sha256(), figures.get(1).sha256());
    }

    @Test
    void limitIsRespected() throws Exception {
        byte[] bytes;
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            picture(doc, png(100, 100, Color.BLUE), 100, 100);
            picture(doc, png(100, 100, Color.RED), 100, 100);
            picture(doc, png(100, 100, Color.GREEN), 100, 100);
            doc.write(out);
            bytes = out.toByteArray();
        }
        FigureExtractor.Extraction ex = FigureExtractor.extract(bytes, "a.docx", 2);
        assertEquals(2, ex.figures().size());
        assertEquals(1, ex.overLimit());
    }

    @Test
    void captionRules() {
        assertTrue(FigureExtractor.isCaption("图 3-2 电源接线示意图"));
        assertTrue(FigureExtractor.isCaption("Figure 2. Board layout"));
        assertTrue(FigureExtractor.isCaption("图2"));
        assertFalse(FigureExtractor.isCaption("如下图所示"));
        assertFalse(FigureExtractor.isCaption("图片上传后点击保存"));
        assertFalse(FigureExtractor.supports("a.txt"));
        assertTrue(FigureExtractor.supports("a.PDF"));
    }

    @Test
    void thumbnailAndRecognitionScaling() throws Exception {
        byte[] big = png(2000, 1000, Color.WHITE);
        byte[] thumb = FigureExtractor.thumbnail(big, 360);
        assertNotNull(thumb);
        BufferedImage t = ImageIO.read(new ByteArrayInputStream(thumb));
        assertEquals(360, t.getWidth());
        BufferedImage r = ImageIO.read(new ByteArrayInputStream(FigureExtractor.forRecognition(big, 1568)));
        assertEquals(1568, r.getWidth());
    }
}
