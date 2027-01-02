package com.shimeta.rag.deep;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DeepTraceTest {

    private static final String TRACE = """
            {"steps":[
             {"stage":"DEEP_ROUND","detail":{"query":"甲店积分","newEvidence":[{"id":"e1","kbId":"k","source":"政策.md","snippet":"参与"}]}},
             {"stage":"DEEP_RESULT","detail":{"stopReason":"CONFLICT","missing":[{"entity":"乙店","field":"积分资格","reason":"资料未说明"}],
               "conflicts":[{"entity":"甲店","field":"积分","values":["参与","不参与"],"evidenceIds":["e1"]}]}},
             {"stage":"DEEP_ANSWER","detail":{"modelRequests":2}}]}
            """;

    @Test
    void readsRoundEvidenceAndBuildsStats() {
        var s = DeepTrace.parse(TRACE);
        assertEquals("甲店积分", s.evidence().get(0).query());
        assertTrue(s.partial());

        var stats = DeepTrace.stats(List.of(TRACE, "{\"steps\":[]}", "坏的 DEEP_RESULT"));
        assertEquals(1, stats.get("total"));
        assertEquals(1.0, stats.get("partialRate"));
        assertEquals(2.0, stats.get("avgModelRequests"));
        assertTrue(stats.get("topMissing").toString().contains("积分资格"));
        assertTrue(stats.get("topConflicts").toString().contains("政策.md"));
    }
}
