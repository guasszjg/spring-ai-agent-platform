package com.shimeta.service.figure;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FigureRecognizersTest {

    private final FigureRecognizers r = new FigureRecognizers(null, null, null);

    @Test
    void parsesJsonEvenWithFenceAndThink() {
        FigureRecognizers.Result res = r.parseVlm("<think>…</think>\n```json\n{\"text\": \"E102 网络异常\", \"description\": \"设备屏幕报错界面\"}\n```");
        assertEquals("E102 网络异常", res.text());
        assertEquals("设备屏幕报错界面", res.description());
    }

    @Test
    void emptyFieldsAreValidNoText() {
        FigureRecognizers.Result res = r.parseVlm("{\"text\": \"\", \"description\": \"商场门头照片\"}");
        assertEquals("", res.text());
        assertEquals("商场门头照片", res.description());
    }

    @Test
    void unescapedQuotesAreReadLoosely() {
        FigureRecognizers.Result res = r.parseVlm("```json\n{ \"text\": \"预览&设置\", \"description\": \"包含中文“预览”、英文符号\"&\"以及中文“设置”的文本界面。\" }\n```");
        assertEquals("预览&设置", res.text());
        assertEquals("包含中文“预览”、英文符号\"&\"以及中文“设置”的文本界面。", res.description());
    }

    @Test
    void notJsonIsFailure() {
        assertThrows(IllegalStateException.class, () -> r.parseVlm("图里写着 E102"));
        assertThrows(IllegalStateException.class, () -> r.parseVlm("{\"foo\": 1}"));
        assertThrows(IllegalStateException.class, () -> r.parseVlm(""));
    }

    @Test
    void retryableErrors() {
        assertEquals(true, FigureRecognitionQueue.retryable(new RuntimeException("HTTP 429 Too Many Requests")));
        assertEquals(true, FigureRecognitionQueue.retryable(new RuntimeException("Read timed out")));
        assertEquals(false, FigureRecognitionQueue.retryable(new RuntimeException("401 Unauthorized")));
    }
}
