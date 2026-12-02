package com.shimeta.service;

import com.shimeta.model.KnowledgeFaq;
import com.shimeta.repository.KnowledgeFaqRepository;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FaqIndexWorkerTest {

    private final KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
    private final KnowledgeFaqRepository faqRepository = mock(KnowledgeFaqRepository.class);
    private final EmbeddingConfigService embeddingConfigService = mock(EmbeddingConfigService.class);
    private final KnowledgeIndexRebuildService rebuildService = mock(KnowledgeIndexRebuildService.class);
    @SuppressWarnings("unchecked")
    private final org.springframework.beans.factory.ObjectProvider<com.shimeta.rag.cache.SemanticCacheService> cacheProvider =
            mock(org.springframework.beans.factory.ObjectProvider.class);
    private final FaqIndexWorker worker = new FaqIndexWorker(kbService, faqRepository, embeddingConfigService, rebuildService,
            cacheProvider, 20, 0);

    @Test
    void indexesPendingFaqsRetryingTransientFailures() {
        List<String> pending = new ArrayList<>(List.of("ok", "flaky", "broken"));
        when(embeddingConfigService.getActiveConfig()).thenReturn(Optional.empty());
        when(faqRepository.findIdsByIndexStatus(eq("kb1"), eq(KnowledgeFaq.INDEX_PENDING), any()))
                .thenAnswer(inv -> List.copyOf(pending));
        when(kbService.indexPendingFaq(eq("kb1"), eq("ok"), any())).thenAnswer(inv -> pending.remove("ok"));
        when(kbService.indexPendingFaq(eq("kb1"), eq("flaky"), any()))
                .thenThrow(new RuntimeException("HTTP 429"))
                .thenAnswer(inv -> pending.remove("flaky"));
        when(kbService.indexPendingFaq(eq("kb1"), eq("broken"), any())).thenThrow(new RuntimeException("向量服务不可用"));

        worker.process("kb1");

        verify(kbService, times(2)).indexPendingFaq(eq("kb1"), eq("flaky"), any());
        verify(kbService, times(FaqIndexWorker.MAX_ATTEMPTS)).indexPendingFaq(eq("kb1"), eq("broken"), any());
        verify(kbService).markFaqIndexFailed("broken", "向量服务不可用");
        verify(kbService, never()).markFaqIndexFailed(eq("ok"), anyString());
        verify(kbService, never()).markFaqIndexFailed(eq("flaky"), anyString());
    }

    @Test
    void retriesTheWholeRoundWhenLoadingPendingFaqsFails() {
        List<String> pending = new ArrayList<>(List.of("a"));
        when(embeddingConfigService.getActiveConfig()).thenReturn(Optional.empty());
        when(faqRepository.findIdsByIndexStatus(eq("kb1"), eq(KnowledgeFaq.INDEX_PENDING), any()))
                .thenThrow(new RuntimeException("connection reset"))
                .thenAnswer(inv -> List.copyOf(pending));
        when(kbService.indexPendingFaq(eq("kb1"), eq("a"), any())).thenAnswer(inv -> pending.remove("a"));

        worker.process("kb1");
        // 第一次查库失败：本轮结束，但重新排队，不会一直停在「索引中」
        org.assertj.core.api.Assertions.assertThat(worker.isQueued("kb1")).isTrue();
        verify(kbService, never()).indexPendingFaq(anyString(), anyString(), any());

        worker.process("kb1");
        verify(kbService).indexPendingFaq(eq("kb1"), eq("a"), any());
        org.assertj.core.api.Assertions.assertThat(pending).isEmpty();
    }

    @Test
    void requeuesWhenRecordingTheFailureItselfFails() {
        when(embeddingConfigService.getActiveConfig()).thenReturn(Optional.empty());
        when(faqRepository.findIdsByIndexStatus(eq("kb1"), eq(KnowledgeFaq.INDEX_PENDING), any())).thenReturn(List.of("x"));
        when(kbService.indexPendingFaq(eq("kb1"), eq("x"), any())).thenThrow(new RuntimeException("向量服务不可用"));
        org.mockito.Mockito.doThrow(new RuntimeException("connection reset")).when(kbService).markFaqIndexFailed(eq("x"), anyString());

        worker.process("kb1");
        // 失败状态没写进去，这条仍是 PENDING：整轮延迟重来，不会被丢下
        org.assertj.core.api.Assertions.assertThat(worker.isQueued("kb1")).isTrue();
    }

    @Test
    void startupScanFailureIsRetriedAndThenSchedulesPendingKnowledgeBases() {
        when(faqRepository.findKnowledgeBaseIdsByIndexStatus(KnowledgeFaq.INDEX_PENDING))
                .thenThrow(new RuntimeException("database starting up"))
                .thenReturn(List.of("kb1", "kb2"));
        org.assertj.core.api.Assertions.assertThat(worker.scanPending()).isFalse();
        org.assertj.core.api.Assertions.assertThat(worker.isQueued("kb1")).isFalse();
        org.assertj.core.api.Assertions.assertThat(worker.scanPending()).isTrue();
        org.assertj.core.api.Assertions.assertThat(worker.isQueued("kb1")).isTrue();
        org.assertj.core.api.Assertions.assertThat(worker.isQueued("kb2")).isTrue();
    }

    @Test
    void clearingTheCacheIsRetried() {
        com.shimeta.rag.cache.SemanticCacheService cache = mock(com.shimeta.rag.cache.SemanticCacheService.class);
        when(cacheProvider.getIfAvailable()).thenReturn(cache);
        org.mockito.Mockito.doThrow(new RuntimeException("deadlock")).doNothing().when(cache).clearCache("kb1");
        org.assertj.core.api.Assertions.assertThat(worker.clearCache("kb1")).isTrue();
        verify(cache, times(2)).clearCache("kb1");
    }

    @Test
    void waitsWhileTheKnowledgeBaseIsBeingRebuilt() {
        when(rebuildService.isRunning("kb1")).thenReturn(true);
        worker.process("kb1");
        verify(faqRepository, never()).findIdsByIndexStatus(anyString(), anyString(), any());
        verify(kbService, never()).indexPendingFaq(anyString(), anyString(), any());
    }
}
