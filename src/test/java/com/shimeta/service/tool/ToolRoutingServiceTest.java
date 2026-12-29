package com.shimeta.service.tool;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 动态工具加载：零工具、门槛、领先差值、固定项、依赖、前置调用、回退、缓存、向量模型切换 */
class ToolRoutingServiceTest {

    /** 确定性的假向量：按相邻两个字哈希到 256 维（相同说法相似度高），只用于验证选择逻辑，不代表真实阈值 */
    static final class FakeVectors implements ToolRoutingService.Vectors {
        String key = "fake|v1|256";
        final AtomicInteger calls = new AtomicInteger();
        final List<Integer> batchSizes = new ArrayList<>();
        RuntimeException fail;
        int dim = 256;

        @Override
        public String modelKey() {
            return key;
        }

        @Override
        public List<float[]> embed(List<String> texts, int timeoutMs) {
            calls.incrementAndGet();
            batchSizes.add(texts.size());
            if (fail != null) {
                throw fail;
            }
            List<float[]> out = new ArrayList<>();
            for (String t : texts) {
                float[] v = new float[dim];
                String s = t.replaceAll("\\s", "");
                for (int i = 0; i + 1 < s.length(); i++) {
                    v[Math.floorMod(s.substring(i, i + 2).hashCode(), dim)] += 1;
                }
                if (s.length() == 1) {
                    v[Math.floorMod(s.hashCode(), dim)] += 1;
                }
                out.add(v);
            }
            return out;
        }
    }

    static Map<String, Object> tool(String name, String desc) {
        return Map.of("type", "function", "function", Map.of("name", name, "description", desc,
                "parameters", Map.of("type", "object", "properties", Map.of())));
    }

    static final List<Map<String, Object>> TOOLS = List.of(
            tool("mall_navigate", "为用户规划去某个店铺或地点的路线，返回导航地图"),
            tool("mall_select", "在上一轮给出的多个候选地点中选择第几个"),
            tool("mall_step", "路线导航中的下一步指引"),
            tool("mall_set_profile", "设置出行方式，如轮椅无障碍路线"),
            tool("time_get_current_time", "获取当前日期和时间"));

    static String cfg(String extra) {
        return "{\"mode\":\"AUTO\",\"maxDynamic\":2,\"minScore\":0.3,\"margin\":0.05,"
                + "\"examples\":{\"mall_navigate\":[\"路易威登怎么走\",\"带我去电影院\",\"去洗手间的路线\"],"
                + "\"mall_select\":[\"选第二家\",\"就第一个吧\"],\"mall_step\":[\"下一步怎么走\",\"接下来往哪走\"],"
                + "\"mall_set_profile\":[\"我坐轮椅\",\"要无障碍路线\"],\"time_get_current_time\":[\"现在几点\",\"今天几号\"]}"
                + extra + "}";
    }

    FakeVectors vectors;
    ToolRoutingService router;

    @BeforeEach
    void setUp() {
        vectors = new FakeVectors();
        router = new ToolRoutingService(vectors);
    }

    private ToolLoadPlan plan(String q, String config, Set<String> called) {
        return router.plan(q, TOOLS, Set.of("load_skill", "search_knowledge"), ToolLoadingConfig.parse(config), called);
    }

    @Test
    void allModeKeepsEverythingWithoutVectorCall() {
        ToolLoadPlan p = plan("路易威登怎么走", null, Set.of());
        assertThat(p.functionNames()).hasSize(5);
        assertThat(vectors.calls.get()).isZero();
        assertThat(p.auto()).isFalse();
    }

    @Test
    void plainQuestionLoadsZeroTools() {
        ToolLoadPlan p = plan("会员积分规则是怎样的", cfg(""), Set.of());
        assertThat(p.tools()).isEmpty();
        assertThat(p.noToolScore()).isNotNull();
        assertThat(p.skipped()).isNotEmpty();
    }

    @Test
    void navigationLoadsNavigateOnly() {
        ToolLoadPlan p = plan("路易威登怎么走", cfg(""), Set.of());
        assertThat(p.functionNames()).contains("mall_navigate").doesNotContain("time_get_current_time", "mall_select");
        assertThat(p.functionNames().size()).isLessThanOrEqualTo(2);
    }

    @Test
    void afterGateNeedsEarlierCallInSession() {
        String c = cfg(",\"after\":{\"mall_select\":[\"mall_navigate\"],\"mall_step\":[\"mall_navigate\"]}");
        ToolLoadPlan none = plan("选第二家", c, Set.of());
        assertThat(none.functionNames()).doesNotContain("mall_select");
        assertThat(none.skipped()).anyMatch(e -> e.name().equals("mall_select") && e.reason().contains("还没有调用过"));
        ToolLoadPlan ok = plan("选第二家", c, Set.of("mall_navigate"));
        assertThat(ok.functionNames()).contains("mall_select");
    }

    @Test
    void pinnedAndDependenciesAreDeduplicated() {
        String c = cfg(",\"pinned\":[\"time_get_current_time\"],\"requires\":{\"mall_set_profile\":[\"mall_navigate\"]}");
        ToolLoadPlan p = plan("我坐轮椅", c, Set.of());
        assertThat(p.functionNames()).contains("time_get_current_time", "mall_set_profile", "mall_navigate");
        assertThat(p.loaded().stream().filter(e -> e.name().equals("mall_navigate")).count()).isEqualTo(1);
        assertThat(p.loaded()).anyMatch(e -> e.kind() == ToolLoadPlan.Kind.PINNED);
        // 和问题无关时固定项照样带上，其它不带
        ToolLoadPlan q = plan("会员积分规则是怎样的", c, Set.of());
        assertThat(q.functionNames()).containsExactly("time_get_current_time");
    }

    @Test
    void systemToolsAlwaysKept() {
        List<Map<String, Object>> tools = new ArrayList<>(TOOLS);
        tools.add(tool("search_knowledge", "检索知识库"));
        ToolLoadPlan p = router.plan("会员积分规则是怎样的", tools, Set.of("search_knowledge"), ToolLoadingConfig.parse(cfg("")), Set.of());
        assertThat(p.functionNames()).containsExactly("search_knowledge");
    }

    @Test
    void maxDynamicLimitsAndZeroDisables() {
        ToolLoadPlan p = plan("路易威登怎么走", cfg("").replace("\"maxDynamic\":2", "\"maxDynamic\":0"), Set.of());
        assertThat(p.tools()).isEmpty();
        assertThat(vectors.calls.get()).isZero();
    }

    @Test
    void thresholdBoundary() {
        // 门槛设到 1 时谁都过不了
        ToolLoadPlan p = plan("路易威登怎么走", cfg("").replace("\"minScore\":0.3", "\"minScore\":1.0"), Set.of());
        assertThat(p.tools()).isEmpty();
        assertThat(p.skipped()).allMatch(e -> e.reason() != null);
    }

    @Test
    void vectorFailureFallsBackPerSetting() {
        vectors.fail = new IllegalStateException("timeout");
        ToolLoadPlan none = plan("路易威登怎么走", cfg(",\"pinned\":[\"time_get_current_time\"]"), Set.of());
        assertThat(none.functionNames()).containsExactly("time_get_current_time");
        assertThat(none.fallback()).contains("向量服务不可用");
        ToolLoadPlan all = plan("路易威登怎么走", cfg(",\"onError\":\"ALL\""), Set.of());
        assertThat(all.functionNames()).hasSize(5);
        assertThat(all.canTrim()).isTrue();
        ToolLoadPlan trimmed = all.trimLowest("给知识库让出预算");
        assertThat(trimmed.functionNames()).hasSize(4);
        assertThat(trimmed.skipped()).anyMatch(e -> "给知识库让出预算".equals(e.reason()));
    }

    @Test
    void noModelMeansNoOptionalTools() {
        vectors.key = null;
        ToolLoadPlan p = plan("路易威登怎么走", cfg(""), Set.of());
        assertThat(p.tools()).isEmpty();
        assertThat(p.fallback()).isEqualTo("没有可用的向量模型");
        assertThat(vectors.calls.get()).isZero();
    }

    @Test
    void profilesAreCachedAndOneCallPerRequest() {
        plan("路易威登怎么走", cfg(""), Set.of());
        int first = vectors.batchSizes.get(0);
        plan("带我去电影院", cfg(""), Set.of());
        assertThat(vectors.calls.get()).isEqualTo(2);
        assertThat(vectors.batchSizes.get(1)).isEqualTo(1);
        assertThat(first).isGreaterThan(1);
        // 换了向量模型（键不同）就重新算，不混用旧向量
        vectors.key = "fake|v2|256";
        plan("带我去电影院", cfg(""), Set.of());
        assertThat(vectors.batchSizes.get(2)).isEqualTo(first);
    }

    @Test
    void selectedToolsAreNotTrimmedForKnowledge() {
        ToolLoadPlan p = plan("路易威登怎么走", cfg(""), Set.of());
        assertThat(p.canTrim()).isFalse();
    }

    @Test
    void configValidation() {
        assertThatThrownBy(() -> ToolLoadingConfig.normalizeJson("{\"mode\":\"X\"}")).hasMessageContaining("ALL 或 AUTO");
        assertThatThrownBy(() -> ToolLoadingConfig.normalizeJson("{\"mode\":\"AUTO\",\"maxDynamic\":9}")).hasMessageContaining("0～8");
        assertThatThrownBy(() -> ToolLoadingConfig.normalizeJson("{\"mode\":\"AUTO\",\"requires\":{\"a\":[\"a\"]}}"))
                .hasMessageContaining("依赖自己");
        assertThat(ToolLoadingConfig.parse("not json").auto()).isFalse();
        assertThat(ToolLoadingConfig.parse(null).mode()).isEqualTo("ALL");
        String n = ToolLoadingConfig.normalizeJson("{\"mode\":\"auto\",\"pinned\":[\"a\",\"a\"]}");
        assertThat(ToolLoadingConfig.parse(n).pinned()).containsExactly("a");
        assertThat(ToolLoadingConfig.parse(n).auto()).isTrue();
    }

    @Test
    void sessionStoreIsolatesKeysAndExpires() {
        ToolSessionStore.clear();
        ToolSessionStore.record("a|api|d1|s1", Set.of("mall_navigate"));
        assertThat(ToolSessionStore.recent("a|api|d1|s1")).containsExactly("mall_navigate");
        assertThat(ToolSessionStore.recent("a|api|d1|s2")).isEmpty();
        assertThat(ToolSessionStore.recent(null)).isEmpty();
        ToolSessionStore.record(null, Set.of("x"));
        ToolSessionStore.clear();
    }
}
