package com.shimeta.rag;

import com.shimeta.rag.pipeline.ContextBudgetPruner;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class RetrievalBudgetStatsTest {

    private static RetrievedChunk chunk(String id, int tokens) {
        return RetrievedChunk.builder().chunkId(id).content("正文" + id).tokenCount(tokens)
                .metadata(Map.of("parentExpanded", true)).build();
    }

    @Test
    void reportsChunksDroppedByTheTokenBudget() {
        List<RetrievedChunk> topK = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            topK.add(chunk("c" + i, 800));
        }
        ContextBudgetPruner.PruneResult pruned = new ContextBudgetPruner().prune(topK, 3000);
        Map<String, Object> stats = SpringAiKnowledgeBaseProvider.budgetStats(6, 9, topK, pruned, 3000);

        assertThat(stats).containsEntry("topK", 6).containsEntry("candidates", 9).containsEntry("afterTopK", 6)
                .containsEntry("kept", 3).containsEntry("droppedByBudget", 3).containsEntry("budgetTokens", 3000)
                .containsEntry("usedTokens", 2400L).containsEntry("parentExpanded", 6L);
        assertThat(SpringAiKnowledgeBaseProvider.budgetSummary(stats))
                .isEqualTo("Top K 6 → 交给模型 3 条，预算不足丢掉 3 条（已用 2400 / 3000 tokens）");
    }

    @Test
    void saysWhenFewerChunksThanTopKWereAvailable() {
        List<RetrievedChunk> topK = List.of(chunk("a", 300), chunk("b", 300));
        ContextBudgetPruner.PruneResult pruned = new ContextBudgetPruner().prune(topK, null);
        Map<String, Object> stats = SpringAiKnowledgeBaseProvider.budgetStats(6, 2, topK, pruned, null);

        assertThat(stats).containsEntry("droppedByBudget", 0).containsEntry("budgetTokens", ContextBudgetPruner.DEFAULT_MAX_CONTEXT_TOKENS);
        assertThat(SpringAiKnowledgeBaseProvider.budgetSummary(stats))
                .isEqualTo("Top K 6 → 交给模型 2 条，可用片段只有 2 条（已用 600 / 3000 tokens）");
    }
}
