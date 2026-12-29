package com.shimeta.service.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.EmbeddingConfig;
import com.shimeta.rag.pipeline.LocalEmbeddingService;
import com.shimeta.service.AiChatService;
import com.shimeta.service.EmbeddingConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 2.3.4 优化：向量复用、复合问题、上下文预算保护、依赖完整性、后台预计算、二次补充加载 */
class ToolLoadingOptimizationTest {

    ToolRoutingServiceTest.FakeVectors vectors;
    ToolRoutingService router;

    @BeforeEach
    void setUp() {
        vectors = new ToolRoutingServiceTest.FakeVectors();
        router = new ToolRoutingService(vectors);
        RequestVectorCache.end();
        ToolTurnState.clear();
    }

    @AfterEach
    void tearDown() {
        RequestVectorCache.end();
        ToolTurnState.clear();
    }

    private ToolLoadPlan plan(String q, String extra, Set<String> called) {
        return router.plan(q, ToolRoutingServiceTest.TOOLS, Set.of(), ToolLoadingConfig.parse(ToolRoutingServiceTest.cfg(extra)), called);
    }

    // ---------- 1. 向量复用 ----------

    @Test
    void queryVectorReusedWithinRequestAndWarmProfilesMeanNoCall() {
        assertThat(router.warm(ToolRoutingServiceTest.TOOLS, ToolLoadingConfig.parse(ToolRoutingServiceTest.cfg("")))).isPositive();
        int afterWarm = vectors.calls.get();
        RequestVectorCache.begin();
        RequestVectorCache.put(vectors.modelKey(), "路易威登怎么走", vectors.embed(List.of("路易威登怎么走"), 0).get(0));
        int before = vectors.calls.get();
        ToolLoadPlan p = plan("路易威登怎么走", "", Set.of());
        assertThat(vectors.calls.get()).isEqualTo(before);
        assertThat(p.embeddingCalls()).isZero();
        assertThat(p.reusedVectors()).isEqualTo(1);
        assertThat(p.functionNames()).contains("mall_navigate");
        assertThat(afterWarm).isPositive();
    }

    @Test
    void routingVectorIsSharedWithRetrievalEmbedding() {
        EmbeddingConfigService svc = mock(EmbeddingConfigService.class);
        EmbeddingConfig c = new EmbeddingConfig();
        c.setId("e1");
        c.setModelName("m");
        c.setDimension(4);
        c.setBaseUrl("http://x");
        when(svc.getActiveConfig()).thenReturn(Optional.of(c));
        when(svc.decryptHeaders(any())).thenReturn(Map.of());
        when(svc.requestEmbeddings(any(), any(), any(), any(), anyList(), any(), any()))
                .thenAnswer(inv -> {
                    List<String> texts = inv.getArgument(4);
                    List<float[]> out = new ArrayList<>();
                    texts.forEach(t -> out.add(new float[]{1, 0, 0, 0}));
                    return out;
                });
        LocalEmbeddingService embedding = new LocalEmbeddingService(null, svc);
        RequestVectorCache.begin();
        embedding.embed("商场有哪些火锅店");
        embedding.embed("商场有哪些火锅店");
        verify(svc, times(1)).requestEmbeddings(any(), any(), any(), any(), anyList(), any(), any());
        assertThat(RequestVectorCache.get(RequestVectorCache.modelKey(c), "商场有哪些火锅店")).isNotNull();
        RequestVectorCache.end();
        // 请求外（建索引）不缓存
        embedding.embed("商场有哪些火锅店");
        embedding.embed("商场有哪些火锅店");
        verify(svc, times(3)).requestEmbeddings(any(), any(), any(), any(), anyList(), any(), any());
    }

    // ---------- 2. 复合问题 ----------

    @Test
    void clausesSplitCompoundAndDropNegated() {
        assertThat(ToolRoutingService.clauses("推荐一家火锅店并带我去"))
                .containsExactly("推荐一家火锅店并带我去", "推荐一家火锅店", "带我去");
        assertThat(ToolRoutingService.clauses("我不需要导航，只想问积分")).containsExactly("只想问积分");
        assertThat(ToolRoutingService.clauses("不用带路，告诉我有几家火锅店")).containsExactly("告诉我有几家火锅店");
        assertThat(ToolRoutingService.clauses("路易威登怎么走")).containsExactly("路易威登怎么走");
    }

    @Test
    void negatedNavigationClauseDoesNotLoadNavigation() {
        ToolLoadPlan p = plan("不用带我去电影院，告诉我会员积分规则", "", Set.of());
        assertThat(p.functionNames()).doesNotContain("mall_navigate");
    }

    @Test
    void negativeExamplesBlockConfusableTool() {
        String c = ",\"negatives\":{\"mall_set_profile\":[\"可以带宠物进商场吗\"]}";
        ToolLoadPlan p = plan("可以带宠物进商场吗", c, Set.of());
        assertThat(p.functionNames()).doesNotContain("mall_set_profile");
    }

    // ---------- 4. 依赖完整性 ----------

    @Test
    void brokenDependencyDropsTheTool() {
        List<Map<String, Object>> tools = ToolRoutingServiceTest.TOOLS.stream()
                .filter(t -> !"mall_navigate".equals(ToolLoadPlan.nameOf(t))).toList();
        ToolLoadPlan p = router.plan("我坐轮椅", tools, Set.of(),
                ToolLoadingConfig.parse(ToolRoutingServiceTest.cfg(",\"requires\":{\"mall_set_profile\":[\"mall_navigate\"]}")),
                Set.of(), List.of("mall_navigate"));
        assertThat(p.functionNames()).doesNotContain("mall_set_profile");
        assertThat(p.skipped()).anyMatch(e -> e.name().equals("mall_set_profile") && e.reason().contains("不可用"));
        assertThat(p.skipped()).anyMatch(e -> e.name().equals("mall_navigate") && e.reason().contains("已勾选"));
        assertThat(p.reserve()).doesNotContain("mall_set_profile");
    }

    @Test
    void transitiveDependenciesAndCyclesAreSafe() {
        Map<String, List<String>> req = Map.of("a", List.of("b"), "b", List.of("c", "a"));
        assertThat(ToolRoutingService.dependencies("a", req)).containsExactly("b", "c");
    }

    @Test
    void pinnedUnavailableIsReported() {
        ToolLoadPlan p = plan("会员积分规则是怎样的", ",\"pinned\":[\"gone_tool\"]", Set.of());
        assertThat(p.skipped()).anyMatch(e -> e.name().equals("gone_tool") && e.kind() == ToolLoadPlan.Kind.PINNED);
    }

    @Test
    void gatedToolsAreNotSupplementable() {
        ToolLoadPlan p = plan("会员积分规则是怎样的", ",\"after\":{\"mall_select\":[\"mall_navigate\"]}", Set.of());
        assertThat(p.reserve()).contains("mall_navigate").doesNotContain("mall_select");
    }

    // ---------- 5. 后台预计算 ----------

    @Test
    void manyMissingProfilesAreWarmedInBackground() throws Exception {
        List<Map<String, Object>> many = new ArrayList<>(ToolRoutingServiceTest.TOOLS);
        for (int i = 0; i < 40; i++) {
            many.add(ToolRoutingServiceTest.tool("extra_" + i, "第" + i + "号扩展工具，用于处理第" + i + "类业务"));
        }
        ToolLoadingConfig cfg = ToolLoadingConfig.parse(ToolRoutingServiceTest.cfg("").replace("\"maxDynamic\":2", "\"maxDynamic\":3"));
        router.plan("路易威登怎么走", many, Set.of(), cfg, Set.of());
        assertThat(vectors.batchSizes.get(0)).isLessThanOrEqualTo(ToolRoutingService.MAX_SYNC_TEXTS);
        for (int i = 0; i < 60 && router.cacheSize() < 45 + 13 + 18; i++) {
            Thread.sleep(50);
        }
        int calls = vectors.calls.get();
        ToolLoadPlan p = router.plan("带我去电影院", many, Set.of(), cfg, Set.of());
        assertThat(vectors.calls.get() - calls).isEqualTo(1);
        assertThat(vectors.batchSizes.get(vectors.batchSizes.size() - 1)).isEqualTo(1);
        assertThat(p.skipped()).noneMatch(e -> e.reason().contains("后台准备"));
    }

    // ---------- 3. 上下文预算保护 ----------

    @Test
    void resultsFitRemainingBudgetAndJsonStaysValid() throws Exception {
        ToolTurnState.begin(300, Map.of());
        String small = "{\"state\":\"guiding\",\"poi_id\":\"p1\"}";
        assertThat(ToolTurnState.fitResult("mall_navigate", small)).isEqualTo(small);
        StringBuilder big = new StringBuilder("{\"poi_id\":\"p9\",\"candidates\":[");
        for (int i = 0; i < 80; i++) {
            big.append(i == 0 ? "" : ",").append("{\"name\":\"候选地点第").append(i).append("号店铺\",\"floor\":\"L").append(i % 5).append("\"}");
        }
        big.append("]}");
        String fitted = ToolTurnState.fitResult("mall_navigate", big.toString());
        assertThat(AiChatService.estimateTokens(fitted)).isLessThanOrEqualTo(300);
        var node = new ObjectMapper().readTree(fitted);
        assertThat(node.get("poi_id").asText()).isEqualTo("p9");
        assertThat(node.get("candidates").size()).isBetween(1, 79);
        assertThat(ToolTurnState.trims()).hasSize(1);
        // 剩余太少时换成说明，不截断 JSON
        ToolTurnState.begin(70, Map.of());
        String last = ToolTurnState.fitResult("mall_step", big.toString());
        assertThat(last).contains("放不下");
    }

    @Test
    void plainTextCutAtSentenceAndUnlimitedUntouched() {
        String text = "第一句说明。".repeat(200);
        ToolTurnState.begin(200, Map.of());
        String out = ToolTurnState.fitResult("http_tool", text);
        assertThat(AiChatService.estimateTokens(out)).isLessThanOrEqualTo(200);
        assertThat(out).contains("已截取");
        ToolTurnState.begin(-1, Map.of());
        assertThat(ToolTurnState.fitResult("http_tool", text)).isEqualTo(text);
        ToolTurnState.clear();
        assertThat(ToolTurnState.fitResult("http_tool", text)).isEqualTo(text);
        ToolTurnState.begin(10, Map.of());
        assertThat(ToolTurnState.fitResult("search_knowledge", text)).isEqualTo(text);
    }

    // ---------- 6. 二次补充加载 ----------

    @Test
    void supplementOnlyReserveToolsAndLimited() {
        Map<String, Object> nav = ToolRoutingServiceTest.TOOLS.get(0);
        Map<String, Object> prof = ToolRoutingServiceTest.TOOLS.get(3);
        ToolTurnState.begin(-1, Map.of("mall_set_profile", List.of(prof, nav), "mall_step", List.of(ToolRoutingServiceTest.TOOLS.get(2)),
                "time_get_current_time", List.of(ToolRoutingServiceTest.TOOLS.get(4))));
        assertThat(ToolTurnState.requestSupplement("evil_tool")).isFalse();
        assertThat(ToolTurnState.requestSupplement("mall_set_profile")).isTrue();
        assertThat(ToolTurnState.isSupplied("mall_set_profile")).isTrue();
        assertThat(ToolTurnState.isSupplied("mall_navigate")).isTrue();
        List<Map<String, Object>> next = ToolTurnState.applySupplement(List.of(ToolRoutingServiceTest.TOOLS.get(4)));
        assertThat(next).extracting(ToolLoadPlan::nameOf).containsExactly("time_get_current_time", "mall_set_profile", "mall_navigate");
        // 最多补充 2 个（依赖算在内）
        assertThat(ToolTurnState.requestSupplement("mall_step")).isFalse();
        assertThat(ToolTurnState.applySupplement(next)).isSameAs(next);
    }

    @Test
    void supplementRefusedWhenBudgetTooSmall() {
        ToolTurnState.begin(1, Map.of("mall_step", List.of(ToolRoutingServiceTest.TOOLS.get(2))));
        assertThat(ToolTurnState.requestSupplement("mall_step")).isFalse();
    }

    @Test
    void registryAsksToRetryWithSupplementAndThenAllows() {
        var registry = new com.shimeta.tool.AgentToolRegistry("", mock(com.shimeta.config.OutboundUrlValidator.class));
        try {
            registry.setAllowedFunctions(Set.of());
            ToolTurnState.begin(-1, Map.of("time_get_current_time", List.of(ToolRoutingServiceTest.TOOLS.get(4))));
            assertThat(registry.execute("time_get_current_time", "{}")).contains("请按说明重新调用");
            assertThat(registry.calledFunctions()).isEmpty();
            assertThat(registry.execute("time_get_current_time", "{}")).doesNotContain("没有提供");
            assertThat(registry.execute("bocha_web_search", "{}")).contains("不能调用");
        } finally {
            registry.clearCurrentContext();
        }
    }
}