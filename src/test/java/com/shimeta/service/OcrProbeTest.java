package com.shimeta.service;

import com.shimeta.rag.parser.OnlineCloudOcrService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/** OCR 连通测试：真正识别一张写着「OCR 2026」的图；在线地址只填到 /v1 时补全 */
class OcrProbeTest {

    @Test
    @DisplayName("测试图片能生成，是一张 PNG")
    void probeImage() throws IOException {
        byte[] png = OcrConfigService.probeImage();
        assertThat(png.length).isGreaterThan(500);
        assertThat(ImageIO.read(new ByteArrayInputStream(png)).getWidth()).isEqualTo(520);
    }

    @Test
    @DisplayName("认出 2026 才算通过，空白和大小写不影响")
    void recognized() {
        assertThat(OcrConfigService.recognized("OCR 2026")).isTrue();
        assertThat(OcrConfigService.recognized("ocr\n20 26")).isTrue();
        assertThat(OcrConfigService.recognized("日本国旗")).isFalse();
        assertThat(OcrConfigService.recognized("")).isFalse();
        assertThat(OcrConfigService.recognized(null)).isFalse();
    }

    @Test
    @DisplayName("在线 OCR 地址：/v1 结尾补 /chat/completions，完整地址原样")
    void chatUrl() {
        assertThat(OnlineCloudOcrService.chatUrl("http://192.168.48.111:11434/v1"))
                .isEqualTo("http://192.168.48.111:11434/v1/chat/completions");
        assertThat(OnlineCloudOcrService.chatUrl("http://h:11434/v1/")).isEqualTo("http://h:11434/v1/chat/completions");
        assertThat(OnlineCloudOcrService.chatUrl("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"))
                .isEqualTo("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions");
        assertThat(OnlineCloudOcrService.chatUrl("https://ocr.example.com/api/recognize"))
                .isEqualTo("https://ocr.example.com/api/recognize");
    }
}
