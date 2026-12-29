package com.shimeta.tool;

import com.shimeta.config.OutboundUrlValidator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 执行白名单：只执行本轮发给模型的函数；模型猜函数名、调用没下发的工具时不执行 */
class ToolAllowListTest {

    private final AgentToolRegistry registry = new AgentToolRegistry("", mock(OutboundUrlValidator.class));

    @AfterEach
    void tearDown() {
        registry.clearCurrentContext();
    }

    @Test
    void refusesToolsNotSentThisTurn() {
        registry.setAllowedFunctions(Set.of("time_get_current_time"));
        assertThat(registry.execute("bocha_web_search", "{\"query\":\"x\"}")).contains("本轮没有提供");
        assertThat(registry.execute("mall_navigate", "{}")).contains("本轮没有提供");
        assertThat(registry.execute("time_get_current_time", "{}")).doesNotContain("本轮没有提供");
        assertThat(registry.calledFunctions()).containsExactly("time_get_current_time");
    }

    @Test
    void emptyAllowListMeansNoTools() {
        registry.setAllowedFunctions(List.of());
        assertThat(registry.execute("time_get_current_time", "{}")).contains("本轮没有提供");
        assertThat(registry.calledFunctions()).isEmpty();
    }

    @Test
    void clearedBetweenRequests() {
        registry.setAllowedFunctions(Set.of());
        registry.clearCurrentContext();
        assertThat(registry.execute("time_get_current_time", "{}")).doesNotContain("本轮没有提供");
    }
}