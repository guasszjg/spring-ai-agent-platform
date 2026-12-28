package com.shimeta.rag;

import com.shimeta.rag.pipeline.Bm25KeywordIndex;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** v2.3.0 第三批：自动权重、二次检索的核心词 */
class RetrievalStrategyTest {

    private record Chunk(String getId, String getContent, String getContextTitle) implements KnowledgeDocumentChunkRepository.ChunkText {
    }

    private record Fp(Long getCount, Long getTotalLength, String getMinId, String getMaxId)
            implements KnowledgeDocumentChunkRepository.ChunkFingerprint {
    }

    @Test
    void weightModeByQuestion() {
        assertThat(SpringAiKnowledgeBaseProvider.weightMode("路易威登在哪", true)).isEqualTo(SpringAiKnowledgeBaseProvider.WEIGHT_NAME);
        assertThat(SpringAiKnowledgeBaseProvider.weightMode("V7.0.0 安装包在哪下载", false)).isEqualTo(SpringAiKnowledgeBaseProvider.WEIGHT_NAME);
        assertThat(SpringAiKnowledgeBaseProvider.weightMode("ShiMeta DS-2100 支持几路", false)).isEqualTo(SpringAiKnowledgeBaseProvider.WEIGHT_NAME);
        assertThat(SpringAiKnowledgeBaseProvider.weightMode("广告机怎么发布节目", false)).isEqualTo(SpringAiKnowledgeBaseProvider.WEIGHT_HOWTO);
        assertThat(SpringAiKnowledgeBaseProvider.weightMode("有适合小朋友的餐厅吗", false)).isNull();
        assertThat(SpringAiKnowledgeBaseProvider.autoWeights(SpringAiKnowledgeBaseProvider.WEIGHT_NAME)).containsExactly(0.3, 0.7);
        // 手动调过权重就不自动
        assertThat(SpringAiKnowledgeBaseProvider.isDefaultWeights(0.5, 0.5)).isTrue();
        assertThat(SpringAiKnowledgeBaseProvider.isDefaultWeights(0.7, 0.3)).isFalse();
    }

    private static Bm25KeywordIndex index() {
        List<Chunk> chunks = new ArrayList<>();
        chunks.add(new Chunk("h1", "新京熹·北京涮肉火锅，经营品类：火锅/烤肉店", null));
        chunks.add(new Chunk("h2", "三出山·跷脚牛肉火锅，经营品类：火锅", null));
        for (int i = 0; i < 40; i++) {
            chunks.add(new Chunk("m" + i, "商场服务说明第" + i + "条：带孩子逛商场请注意安全，地方宽敞", null));
        }
        KnowledgeDocumentChunkRepository repo = mock(KnowledgeDocumentChunkRepository.class);
        when(repo.fingerprintByKnowledgeBaseId(anyString())).thenReturn(new Fp((long) chunks.size(), 1L, "a", "z"));
        when(repo.findTextByKnowledgeBaseId(anyString())).thenReturn(List.copyOf(chunks));
        return new Bm25KeywordIndex(repo, true);
    }

    @Test
    void retryUsesRareKnownTermsAndSkipsWhenSubjectMissing() {
        Bm25KeywordIndex idx = index();
        // 背景词（孩子、商场、地方）到处都有，核心词只剩火锅
        List<String> core = idx.coreTerms("kb", "我想找个地方带孩子吃火锅");
        assertThat(core).containsExactly("火锅");
        assertThat(idx.searchAll("kb", core, 10)).extracting(Bm25KeywordIndex.Hit::id).containsExactlyInAnyOrder("h1", "h2");
        // 问的东西资料里没有：不换个词硬找
        assertThat(idx.coreTerms("kb", "海底捞火锅在哪")).isEmpty();
        assertThat(idx.expansions("kb", "商场有哪些火锅店").get("火锅店")).containsExactly("火锅");
    }
}
