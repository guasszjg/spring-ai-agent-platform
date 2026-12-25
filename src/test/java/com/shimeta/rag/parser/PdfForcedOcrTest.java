package com.shimeta.rag.parser;

import com.shimeta.rag.pipeline.ChunkSettings;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PDF 强制 OCR：每页转图片后逐页 OCR，不读文字层 */
class PdfForcedOcrTest {

    /** 记录收到的图片，按页返回固定文字；第 failPage 页返回失败 */
    static class FakeOcr implements OcrService {
        final List<String> names = new ArrayList<>();
        final List<Integer> sizes = new ArrayList<>();
        int failPage = -1;
        boolean available = true;

        @Override
        public String getProviderName() {
            return "FAKE";
        }

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public OcrResult parseImage(byte[] imageBytes, String filename) {
            names.add(filename);
            sizes.add(imageBytes.length);
            int page = names.size();
            if (page == failPage) {
                return OcrResult.ofFailure("识别超时");
            }
            return OcrResult.ofSuccess("第" + page + "页识别出的文字，营业时间十点到二十二点。", 0.9, 1);
        }
    }

    private static byte[] pdf(int pages) throws IOException {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int i = 0; i < pages; i++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                    cs.newLineAtOffset(72, 700);
                    cs.showText("TEXT LAYER PAGE " + (i + 1));
                    cs.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    @DisplayName("强制 OCR：每页转成 PNG 交给 OCR，结果用识别文字而不是文字层")
    void forcedOcrUsesImages() throws IOException {
        FakeOcr ocr = new FakeOcr();
        DocumentParsingService service = new DocumentParsingService(ocr);
        DocumentParsingService.ParseResult r = service.parse(pdf(3), "手册.pdf", true);
        assertThat(ocr.names).containsExactly("手册-p1.png", "手册-p2.png", "手册-p3.png");
        assertThat(ocr.sizes).allMatch(n -> n > 1000);
        assertThat(r.parserType()).isEqualTo("PDF_FORCED_OCR");
        assertThat(r.text()).contains("第1页识别出的文字").contains("第3页识别出的文字").doesNotContain("TEXT LAYER");
        assertThat(r.metadata()).containsEntry("ocrPages", 3).containsEntry("ocrForced", true);

        // 不勾强制 OCR 时照常读文字层（这里没有 OCR 服务，文字很少也只用文字层）
        DocumentParsingService.ParseResult normal = new DocumentParsingService(null).parse(pdf(1), "手册.pdf", false);
        assertThat(normal.text()).contains("TEXT LAYER");
        assertThat(normal.parserType()).isNotEqualTo("PDF_FORCED_OCR");
    }

    @Test
    @DisplayName("某页失败跳过；没有 OCR 服务、全部失败时报错，不降级成纯文本")
    void failures() throws IOException {
        FakeOcr ocr = new FakeOcr();
        ocr.failPage = 2;
        DocumentParsingService.ParseResult r = new DocumentParsingService(ocr).parse(pdf(3), "a.pdf", true);
        assertThat(r.metadata()).containsEntry("ocrPages", 2).containsEntry("ocrFailedPages", 1);
        assertThat(r.text()).doesNotContain("第2页");

        FakeOcr off = new FakeOcr();
        off.available = false;
        assertThatThrownBy(() -> new DocumentParsingService(off).parse(pdf(1), "a.pdf", true))
                .isInstanceOf(DocumentParsingService.PdfOcrException.class).hasMessageContaining("OCR");
        assertThatThrownBy(() -> new DocumentParsingService(null).parse(pdf(1), "a.pdf", true))
                .isInstanceOf(DocumentParsingService.PdfOcrException.class);

        FakeOcr allFail = new FakeOcr() {
            @Override
            public OcrResult parseImage(byte[] imageBytes, String filename) {
                return OcrResult.ofFailure("服务不可用");
            }
        };
        assertThatThrownBy(() -> new DocumentParsingService(allFail).parse(pdf(2), "a.pdf", true))
                .hasMessageContaining("没有从任何一页识别出文字");
    }

    @Test
    @DisplayName("分块设置：只勾强制 OCR 也会保存；分块参数仍算默认")
    void chunkSettingsCarryFlag() {
        ChunkSettings s = ChunkSettings.parse("{\"mode\":\"PARENT_CHILD\",\"pdfOcr\":true}");
        assertThat(s).isNotNull();
        assertThat(s.pdfOcr()).isTrue();
        assertThat(s.customChunking()).isFalse();
        assertThat(s.toJson()).contains("\"pdfOcr\":true");
        assertThat(ChunkSettings.stored(s.toJson()).pdfOcr()).isTrue();
        assertThat(ChunkSettings.parse("{\"mode\":\"PARENT_CHILD\"}")).isNull();
    }
}
