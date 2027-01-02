package com.shimeta.service;

import com.shimeta.rag.RetrievedChunk;
import com.shimeta.service.entity.EntityQuery;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class EvidenceCacheCheckTest {

    private final List<EntityQuery.Candidate> named = List.of(new EntityQuery.Candidate(
            "1", "kb1", "乙眼镜", "2楼", null, Map.of(), Set.of(), Set.of(), Map.of()));

    private static RetrievedChunk chunk(String text, boolean cached) {
        return RetrievedChunk.builder().content(text)
                .metadata(cached ? Map.of("semanticCacheHit", true) : Map.of()).build();
    }

    @Test
    void cachedResultWithoutTheAskedNameIsNotUsed() {
        assertTrue(KnowledgeBaseService.staleCacheHit(List.of(chunk("甲面馆在 3 楼", true)), "乙眼镜在几楼", named));
        assertFalse(KnowledgeBaseService.staleCacheHit(List.of(chunk("乙眼镜在 2 楼", true)), "乙眼镜在几楼", named));
        assertFalse(KnowledgeBaseService.staleCacheHit(List.of(chunk("甲面馆在 3 楼", false)), "乙眼镜在几楼", named));
    }
}
