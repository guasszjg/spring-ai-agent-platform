package com.shimeta.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 分批全部通过：按目标分批、游标前进、同一目标的候选一起处理、处理不了的不会让循环停不下来 */
class ApproveBatchTest {

    record Cand(String target, String text) {
    }

    @Test
    @DisplayName("按目标排序分批，同一目标的候选在同一批，游标走完后 done")
    void batches() {
        List<Cand> cands = List.of(new Cand("t3", "a"), new Cand("t1", "b"), new Cand("t2", "c"), new Cand("t1", "d"),
                new Cand("t4", "e"));
        List<List<String>> seen = new ArrayList<>();
        String after = null;
        int rounds = 0;
        while (true) {
            Map<String, Object> r = AliasGenService.batchOf(cands, Cand::target, after, 2, batch -> {
                seen.add(batch.stream().map(Cand::text).toList());
                return Map.of("approved", batch.size(), "skipped", List.of());
            });
            rounds++;
            after = (String) r.get("cursor");
            if (Boolean.TRUE.equals(r.get("done"))) {
                assertThat(r.get("remaining")).isEqualTo(0);
                break;
            }
            assertThat(rounds).isLessThan(10);
        }
        assertThat(rounds).isEqualTo(2);
        assertThat(seen.get(0)).containsExactlyInAnyOrder("b", "d", "c");
        assertThat(seen.get(1)).containsExactlyInAnyOrder("a", "e");
    }

    @Test
    @DisplayName("没有可处理的候选：直接 done，不调用处理")
    void empty() {
        Map<String, Object> r = AliasGenService.batchOf(List.<Cand>of(), Cand::target, null, 20, b -> {
            throw new AssertionError("不应调用");
        });
        assertThat(r).containsEntry("done", true).containsEntry("approved", 0).containsEntry("processedTargets", 0);
    }
}
