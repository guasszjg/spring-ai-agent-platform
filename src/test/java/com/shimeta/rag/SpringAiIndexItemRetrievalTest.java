package com.shimeta.rag;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocumentChunk;
import com.shimeta.rag.cache.SemanticCacheService;
import com.shimeta.rag.engine.RetrievalRequest;
import com.shimeta.rag.pipeline.ContextBudgetPruner;
import com.shimeta.rag.pipeline.DocumentChunker;
import com.shimeta.rag.pipeline.KeywordRetriever;
import com.shimeta.rag.pipeline.LocalEmbeddingService;
import com.shimeta.rag.pipeline.QueryTransformer;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** v2.1.0 C：补充索引项只用于召回，命中后交给模型的是原分块内容 */
class SpringAiIndexItemRetrievalTest {

    @Test
    @DisplayName("经由索引项命中：返回原分块内容和原分块 ID，标为 INDEX_ITEM，不和原分块重复出现")
    void indexItemReturnsSourceContent() {
        KnowledgeDocumentChunkRepository repo = mock(KnowledgeDocumentChunkRepository.class);
        KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
        SemanticCacheService cache = mock(SemanticCacheService.class);
        LocalEmbeddingService emb = new LocalEmbeddingService(null);
        SpringAiKnowledgeBaseProvider provider = new SpringAiKnowledgeBaseProvider(repo, kbRepo, new DocumentChunker(), emb,
                new KeywordRetriever(), new QueryTransformer(null), new ContextBudgetPruner(), null, cache, null, null, null);
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb");
        when(kbRepo.findByExternalDatasetId(anyString())).thenReturn(Optional.empty());
        when(kbRepo.findById("kb")).thenReturn(Optional.of(kb));
        when(cache.lookup(anyString(), anyString(), any(), org.mockito.ArgumentMatchers.anyDouble())).thenReturn(Optional.empty());

        KnowledgeDocumentChunk src = new KnowledgeDocumentChunk();
        src.setId("s");
        src.setKnowledgeBaseId("kb");
        src.setDocumentId("doc1");
        src.setChunkIndex(3);
        src.setContent("本商场营业时间为每天上午十点至晚上十点，节假日照常营业。");
        src.setTokenCount(20L);
        src.setEnabled(true);
        src.setEmbedding(emb.serializeVector(emb.embed(src.getContent(), 1024)));
        KnowledgeDocumentChunk idx = new KnowledgeDocumentChunk();
        idx.setId("i");
        idx.setKnowledgeBaseId("kb");
        idx.setChunkType(KnowledgeDocumentChunk.TYPE_INDEX);
        idx.setIndexSourceId("s");
        idx.setIndexDocumentId("doc1");
        idx.setChunkIndex(3);
        idx.setContent("商场几点开门");
        idx.setParentContent(src.getContent());
        idx.setTokenCount(5L);
        idx.setEnabled(true);
        idx.setEmbedding(emb.serializeVector(emb.embed(idx.getContent(), 1024)));
        when(repo.findByKnowledgeBaseIdAndEnabledTrueOrderByChunkIndexAsc("kb")).thenReturn(List.of(src, idx));

        List<RetrievedChunk> out = provider.retrieve("kb", RetrievalRequest.builder().knowledgeBaseId("kb")
                .query("商场几点开门").topK(3).scoreThreshold(0.0).searchMethod("semantic_search").expandParent(false).build());

        assertThat(out).isNotEmpty();
        RetrievedChunk top = out.get(0);
        assertThat(top.matchedBy()).isEqualTo("INDEX_ITEM");
        assertThat(top.chunkId()).isEqualTo("s");
        assertThat(top.documentId()).isEqualTo("doc1");
        assertThat(top.content()).isEqualTo(src.getContent());
        assertThat(top.metadata()).containsEntry("indexQuestion", "商场几点开门");
        assertThat(out).filteredOn(c -> "s".equals(c.chunkId())).hasSize(1);
    }
}
