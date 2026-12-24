package com.shimeta.service;

import com.shimeta.model.OcrConfig;
import com.shimeta.model.RerankConfig;
import com.shimeta.rag.parser.LocalPaddleOcrService;
import com.shimeta.rag.parser.OcrService;
import com.shimeta.rag.parser.OnlineCloudOcrService;
import com.shimeta.rag.parser.ResolvedOcrSettings;
import com.shimeta.rag.parser.RoutingOcrService;
import com.shimeta.repository.OcrConfigRepository;
import com.shimeta.repository.RerankConfigRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Rerank 和 OCR 的备用：设置规则（测试通过、不是生效的那个、只有一个）与失败时改用备用 */
class RerankOcrFallbackTest {

    private static RerankConfig rerank(String id, boolean active, String probe) {
        RerankConfig c = new RerankConfig();
        c.setId(id);
        c.setIsActive(active);
        c.setIsFallback(false);
        c.setLastProbeStatus(probe);
        return c;
    }

    @Test
    @DisplayName("Rerank 备用：生效的和没测通过的不能设；新设一个时取消旧的")
    void rerankFallbackRules() {
        RerankConfigRepository repo = mock(RerankConfigRepository.class);
        RerankConfig active = rerank("a", true, "SUCCESS");
        RerankConfig ok = rerank("b", false, "SUCCESS");
        RerankConfig untested = rerank("c", false, null);
        RerankConfig old = rerank("d", false, "SUCCESS");
        old.setIsFallback(true);
        List<RerankConfig> all = List.of(active, ok, untested, old);
        when(repo.findById(anyString())).thenAnswer(inv -> all.stream().filter(c -> c.getId().equals(inv.getArgument(0))).findFirst());
        when(repo.findAllByOrderByCreatedAtDesc()).thenReturn(all);
        RerankConfigService svc = new RerankConfigService(repo, mock(com.shimeta.config.SecretCrypto.class),
                new com.fasterxml.jackson.databind.ObjectMapper(), null);

        assertThatThrownBy(() -> svc.setFallback("a")).hasMessageContaining("生效");
        assertThatThrownBy(() -> svc.setFallback("c")).hasMessageContaining("连通测试通过");
        svc.setFallback("b");
        assertThat(ok.getIsFallback()).isTrue();
        assertThat(old.getIsFallback()).isFalse();

        // 备用被设为生效后不再是备用
        svc.activate("b");
        assertThat(ok.getIsFallback()).isFalse();
    }

    @Test
    @DisplayName("OCR：生效的识别失败时改用备用；备用也失败就返回原来的失败")
    void ocrFallsBack() {
        LocalPaddleOcrService local = mock(LocalPaddleOcrService.class);
        OnlineCloudOcrService online = mock(OnlineCloudOcrService.class);
        OcrConfigService cfg = mock(OcrConfigService.class);
        when(cfg.resolve()).thenReturn(new ResolvedOcrSettings("LOCAL_PADDLE_OCR", true, "http://127.0.0.1:9000", "", "", 30));
        ResolvedOcrSettings fb = new ResolvedOcrSettings("ONLINE_API", true, "https://ocr.example.com", "k", "qwen-vl-ocr", 60);
        when(cfg.resolveFallback()).thenReturn(fb);
        when(local.getProviderName()).thenReturn("LOCAL_PADDLE_OCR");
        when(local.parseImage(any(), anyString())).thenReturn(OcrService.OcrResult.ofFailure("连接被拒绝"));
        when(online.parseImage(any(), anyString(), eq(fb))).thenReturn(OcrService.OcrResult.ofSuccess("识别结果", 0.9, 1));
        RoutingOcrService routing = new RoutingOcrService(local, online, cfg);

        OcrService.OcrResult r = routing.parseImage(new byte[]{1, 2, 3}, "a.png");
        assertThat(r.success()).isTrue();
        assertThat(r.text()).isEqualTo("识别结果");

        when(online.parseImage(any(), anyString(), eq(fb))).thenReturn(OcrService.OcrResult.ofFailure("超时"));
        assertThat(routing.parseImage(new byte[]{1}, "a.png").errorMessage()).isEqualTo("连接被拒绝");

        when(local.parseImage(any(), anyString())).thenReturn(OcrService.OcrResult.ofSuccess("ok", 0.9, 1));
        routing.parseImage(new byte[]{1}, "b.png");
        verify(online, never()).parseImage(any(), eq("b.png"), any());
    }

    @Test
    @DisplayName("OCR 备用：生效的和没测通过的不能设")
    void ocrFallbackRules() {
        OcrConfigRepository repo = mock(OcrConfigRepository.class);
        OcrConfig active = new OcrConfig();
        active.setId("a");
        active.setIsActive(true);
        active.setLastProbeStatus("SUCCESS");
        OcrConfig ok = new OcrConfig();
        ok.setId("b");
        ok.setIsActive(false);
        ok.setLastProbeStatus("SUCCESS");
        List<OcrConfig> all = List.of(active, ok);
        when(repo.findById(anyString())).thenAnswer(inv -> all.stream().filter(c -> c.getId().equals(inv.getArgument(0))).findFirst());
        when(repo.findAllByOrderByCreatedAtDesc()).thenReturn(all);
        when(repo.findFirstByIsFallbackTrue()).thenAnswer(inv -> all.stream().filter(c -> Boolean.TRUE.equals(c.getIsFallback())).findFirst());
        OcrConfigService svc = new OcrConfigService(repo, mock(com.shimeta.config.SecretCrypto.class));

        assertThatThrownBy(() -> svc.setFallback("a")).hasMessageContaining("生效");
        svc.setFallback("b");
        assertThat(svc.resolveFallback()).isNotNull();
        svc.clearFallback();
        assertThat(svc.resolveFallback()).isNull();
        assertThat(Optional.ofNullable(ok.getIsFallback())).contains(false);
    }
}
