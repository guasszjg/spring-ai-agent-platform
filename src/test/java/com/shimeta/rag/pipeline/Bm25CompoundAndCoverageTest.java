package com.shimeta.rag.pipeline;

import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 208 万象城知识库的问题：「商场有哪些火锅店？」分词得到 [商场, 火锅店]，资料里写的是「火锅」「火锅/烤肉店」，
 * 关键词一路只剩「商场」在命中，吸烟区、AED 这些到处都有「商场」的条目被排到前面。
 */
class Bm25CompoundAndCoverageTest {

    private record Chunk(String getId, String getContent, String getContextTitle) implements KnowledgeDocumentChunkRepository.ChunkText {
    }

    private record Fp(Long getCount, Long getTotalLength, String getMinId, String getMaxId)
            implements KnowledgeDocumentChunkRepository.ChunkFingerprint {
    }

    private static Bm25KeywordIndex index(List<Chunk> chunks) {
        KnowledgeDocumentChunkRepository repo = mock(KnowledgeDocumentChunkRepository.class);
        when(repo.fingerprintByKnowledgeBaseId(anyString())).thenReturn(new Fp((long) chunks.size(), 1000L, "a", "z"));
        when(repo.findTextByKnowledgeBaseId(anyString())).thenReturn(List.copyOf(chunks));
        return new Bm25KeywordIndex(repo, true);
    }

    private static List<Chunk> mall() {
        List<Chunk> list = new ArrayList<>();
        list.add(new Chunk("hot1", "新京熹·北京涮肉火锅，经营品类：火锅/烤肉店，A区B1层", null));
        list.add(new Chunk("hot2", "三出山·跷脚牛肉火锅，经营品类：火锅，C区L4层", null));
        list.add(new Chunk("smoke", "商场的吸烟区在哪里？商场吸烟区位于各区停车场出口", null));
        list.add(new Chunk("aed", "商场有AED吗？商场服务台旁配有AED", null));
        list.add(new Chunk("bus", "商场附近有哪些公交车站？商场东门有公交站", null));
        for (int i = 0; i < 20; i++) {
            list.add(new Chunk("m" + i, "商场服务说明第" + i + "条：会员积分、停车缴费、商场营业时间", null));
        }
        return list;
    }

    @Test
    void compoundQueryWordMatchesShorterWordInDocs() {
        Bm25KeywordIndex.Index idx = Bm25KeywordIndex.Index.build("fp", mall());
        assertThat(idx.subTerms("火锅店")).contains("火锅");
        // 不在索引里的子词不要
        assertThat(idx.subTerms("火锅店")).doesNotContain("锅店");
        // 两个字的词、英文不拆
        assertThat(idx.subTerms("火锅")).isEmpty();
        assertThat(idx.subTerms("shimeta")).isEmpty();
    }

    @Test
    void hotpotQueryRanksHotpotChunksFirstAndBackgroundWordHasLowCoverage() {
        List<Bm25KeywordIndex.Hit> hits = index(mall()).search("kb", "商场有哪些火锅店？", 50);
        assertThat(hits.get(0).id()).startsWith("hot");
        assertThat(hits.get(1).id()).startsWith("hot");
        Map<String, Double> coverage = hits.stream().collect(Collectors.toMap(Bm25KeywordIndex.Hit::id, Bm25KeywordIndex.Hit::coverage));
        assertThat(coverage.get("hot1")).isGreaterThanOrEqualTo(Bm25KeywordIndex.DEFAULT_MIN_COVERAGE);
        // 只命中「商场」的条目覆盖度低，混合检索时不参与融合
        assertThat(coverage.get("smoke")).isLessThan(Bm25KeywordIndex.DEFAULT_MIN_COVERAGE);
        assertThat(coverage.get("aed")).isLessThan(Bm25KeywordIndex.DEFAULT_MIN_COVERAGE);
    }

    @Test
    void wordMissingFromLibraryKeepsCoverageLow() {
        // 「海底捞」资料里没有：只命中「火锅」的条目覆盖度不到一半
        List<Bm25KeywordIndex.Hit> hits = index(mall()).search("kb", "海底捞火锅在哪", 50);
        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).coverage()).isLessThan(1.0);
    }

    @Test
    void singleCommonWordQueryStillFullyCovered() {
        List<Bm25KeywordIndex.Hit> hits = index(mall()).search("kb", "吸烟区", 10);
        assertThat(hits.get(0).id()).isEqualTo("smoke");
        assertThat(hits.get(0).coverage()).isEqualTo(1.0);
    }
}
