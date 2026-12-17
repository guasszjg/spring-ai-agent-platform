package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.UserRole;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KnowledgeDocumentDetailServiceTest {

    private final KnowledgeBaseRepository kbs = mock(KnowledgeBaseRepository.class);
    private final KnowledgeDocumentRepository docs = mock(KnowledgeDocumentRepository.class);
    private final KnowledgeDocumentChunkRepository chunks = mock(KnowledgeDocumentChunkRepository.class);
    private final ResourceAuthorizationService auth = mock(ResourceAuthorizationService.class);
    private final CurrentActor dev = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
    private KnowledgeDocumentDetailService service;

    record Row(String getId, Integer getChunkIndex, String getContent, String getContextTitle, String getParentChunkId,
               Integer getParentLength, String getChunkType, Integer getCharacterCount, Boolean getEnabled)
            implements KnowledgeDocumentChunkRepository.ChunkRow {}

    @BeforeEach
    void setUp() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb1");
        kb.setProvider("SPRING_AI");
        when(kbs.findById("kb1")).thenReturn(Optional.of(kb));
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setId("d1");
        doc.setKnowledgeBaseId("kb1");
        doc.setExternalDocId("ext1");
        doc.setName("商场.pdf");
        when(docs.findById("d1")).thenReturn(Optional.of(doc));
        when(auth.canViewKnowledgeBase(any(), any())).thenReturn(true);
        when(chunks.findRowsByDocumentId("ext1")).thenReturn(List.of(
                new Row("c1", 0, "前檐书店 A区L3", "商场 › 书店", "p1", 800, "CHILD", 9, true),
                new Row("c2", 1, "=1+1 万象影城", "商场 › 休闲", "p1", 800, "CHILD", 10, false),
                new Row("c3", 2, "停车场收费", "商场 › 停车", "p2", 600, "CHILD", 5, true)));
        service = new KnowledgeDocumentDetailService(kbs, docs, chunks, auth, null, null);
    }

    @Test
    void detailAndChunkSearch() {
        Map<String, Object> d = service.detail("kb1", "d1", dev);
        assertThat(d.get("chunkCount")).isEqualTo(3);
        assertThat(d.get("enabledChunkCount")).isEqualTo(2L);
        assertThat(d.get("parentCount")).isEqualTo(2L);
        assertThat(d.get("customChunking")).isEqualTo(false);

        var page = service.chunks("kb1", "d1", "书店", null, 1, 20, dev);
        assertThat(page.getTotal()).isEqualTo(1);
        assertThat(page.getRecords().get(0).get("index")).isEqualTo(1);
        assertThat(service.chunks("kb1", "d1", "商场 停车", null, 1, 20, dev).getTotal()).isEqualTo(1);
        assertThat(service.chunks("kb1", "d1", null, "disabled", 1, 20, dev).getRecords().get(0).get("id")).isEqualTo("c2");
        var second = service.chunks("kb1", "d1", null, null, 2, 2, dev);
        assertThat(second.getRecords()).hasSize(1);
        assertThat(second.getRecords().get(0).get("parentNo")).isEqualTo(2);
    }

    @Test
    void exportEscapesFormulasAndQuotes() {
        String csv = new String(service.exportCsv("kb1", "d1", dev), StandardCharsets.UTF_8);
        assertThat(csv).startsWith("\uFEFF序号");
        assertThat(csv).contains("\"'=1+1 万象影城\"").contains("停用");
    }

    @Test
    void permissionsAndOwnership() {
        when(auth.canViewKnowledgeBase(any(), any())).thenReturn(false);
        assertThatThrownBy(() -> service.detail("kb1", "d1", dev)).isInstanceOf(IllegalStateException.class);
        when(auth.canManageKnowledgeBase(any(), any())).thenReturn(false);
        assertThatThrownBy(() -> service.setChunkEnabled("kb1", "d1", "c1", false, dev)).isInstanceOf(IllegalStateException.class);
        when(auth.canManageKnowledgeBase(any(), any())).thenReturn(true);
        assertThatThrownBy(() -> service.setChunkEnabled("kb1", "d1", "missing", false, dev))
                .hasMessageContaining("切片不存在");
        assertThatThrownBy(() -> service.reparse("kb1", "d1", null, dev)).hasMessageContaining("不支持重新解析");
    }
}
