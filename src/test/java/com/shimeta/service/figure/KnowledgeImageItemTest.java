package com.shimeta.service.figure;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.rag.parser.FigureExtractor;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** M2b：图片数据集里的图（source = UPLOAD）怎么建派生切片内容、上传时的小工具 */
class KnowledgeImageItemTest {

    private static KnowledgeBase kb(boolean imageMode, boolean textRetrieval) {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setContentMode(imageMode ? KnowledgeBase.MODE_TEXT_IMAGE : null);
        kb.setImageTextRetrievalEnabled(textRetrieval);
        kb.setImageDescriptionRetrievalEnabled(true);
        return kb;
    }

    private static KnowledgeFigure item() {
        KnowledgeFigure f = new KnowledgeFigure();
        f.setSource(KnowledgeFigure.SOURCE_UPLOAD);
        return f;
    }

    @Test
    void standaloneIgnoresTextRetrievalSwitchAndRecognitionStatus() {
        KnowledgeFigure f = item();
        assertFalse(FigureDerivedChunks.wanted(kb(true, false), f), "没有任何内容时不入索引");
        f.setCaption("前台广告机接口面板");
        assertTrue(FigureDerivedChunks.wanted(kb(true, false), f), "只有人工说明也要能检索，不看「检索图片文字」开关");
        assertFalse(FigureDerivedChunks.wanted(kb(false, true), f), "纯文字模式不入索引");
        f.setEnabled(false);
        assertFalse(FigureDerivedChunks.wanted(kb(true, true), f), "停用后不入索引");
    }

    @Test
    void standaloneContentPutsCaptionBeforeRecognizedText() {
        KnowledgeFigure f = item();
        f.setCaption("接口面板");
        f.setRecognizedText("HDMI IN\nUSB");
        assertEquals("接口面板\nHDMI IN\nUSB", FigureDerivedChunks.content(kb(true, false), f));
        f.setCaption(null);
        assertEquals("HDMI IN\nUSB", FigureDerivedChunks.content(kb(true, false), f));
        f.setRecognizedText(null);
        assertNull(FigureDerivedChunks.content(kb(true, false), f));
        f.setDescription("一张设备背面的照片");
        assertEquals("图片：上传图片", FigureDerivedChunks.content(kb(true, false), f), "描述不交给模型，只留占位");
    }

    @Test
    void documentFigureRulesUnchanged() {
        KnowledgeFigure f = new KnowledgeFigure();
        f.setCaption("图 1 接线");
        f.setRecognitionStatus(KnowledgeFigure.REC_NONE);
        assertFalse(FigureDerivedChunks.wanted(kb(true, true), f), "文档里的图没识别完还不入索引");
        f.setRecognitionStatus(KnowledgeFigure.REC_TEXT);
        assertFalse(FigureDerivedChunks.wanted(kb(true, false), f), "文档里的图受「检索图片文字」开关控制");
        assertTrue(FigureDerivedChunks.wanted(kb(true, true), f));
    }

    @Test
    void uploadHelpers() throws Exception {
        assertEquals("a.png", KnowledgeImageItemService.displayName("C:\\x\\y\\a.png"));
        assertEquals("图片", KnowledgeImageItemService.displayName("  "));
        assertEquals("png", KnowledgeImageItemService.extensionOf("A.PNG"));
        assertEquals("", KnowledgeImageItemService.extensionOf("noext"));
        assertNull(KnowledgeImageItemService.cleanCaption("   "));
        assertEquals("两行 合并", KnowledgeImageItemService.cleanCaption(" 两行\n合并 "));
        assertEquals(KnowledgeImageItemService.MAX_CAPTION,
                KnowledgeImageItemService.cleanCaption("长".repeat(900)).length());

        BufferedImage big = new BufferedImage(120, 80, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(big, "png", out);
        FigureExtractor.ExtractedFigure ok = FigureExtractor.normalizeUpload(out.toByteArray());
        assertNotNull(ok);
        assertEquals(120, ok.width());
        assertEquals(64, ok.sha256().length());

        BufferedImage tiny = new BufferedImage(10, 10, BufferedImage.TYPE_INT_RGB);
        out.reset();
        ImageIO.write(tiny, "png", out);
        assertNull(FigureExtractor.normalizeUpload(out.toByteArray()), "太小的图不收");
        assertNull(FigureExtractor.normalizeUpload("not an image".getBytes()));
    }
}