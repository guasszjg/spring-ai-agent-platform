package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.ChatGeneration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** 请求里没带的生成参数用智能体保存的值：调试页和线上用同一组温度、最大标记、Top P */
class GenerationDefaultsTest {

    private static Agent agent() {
        Agent a = new Agent();
        a.setTemperature(0.1);
        a.setTopP(0.8);
        a.setMaxTokens(512);
        return a;
    }

    @Test
    void fillsMissingFromAgent() {
        ChatGeneration g = new ChatGeneration();
        g.setWebSearch(false);
        g.setThinking(false);
        ChatGeneration out = AiChatService.withAgentDefaults(g, agent());
        assertEquals(512, out.getMaxTokens());
        assertEquals(0.1, out.getTemperature());
        assertEquals(0.8, out.getTopP());
        assertEquals(false, out.getThinking());
        // 原对象不改
        assertNull(g.getMaxTokens());
    }

    @Test
    void keepsExplicitValues() {
        ChatGeneration g = new ChatGeneration();
        g.setMaxTokens(2048);
        ChatGeneration out = AiChatService.withAgentDefaults(g, agent());
        assertEquals(2048, out.getMaxTokens());
        assertEquals(0.1, out.getTemperature());
        g.setTemperature(0.7);
        g.setTopP(1.0);
        assertSame(g, AiChatService.withAgentDefaults(g, agent()));
    }

    @Test
    void nullUsesAgent() {
        assertEquals(512, AiChatService.withAgentDefaults(null, agent()).getMaxTokens());
    }
}
