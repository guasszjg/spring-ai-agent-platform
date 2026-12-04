package com.shimeta.service;

import com.shimeta.model.LlmProvider;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 原生联网只在通道明确勾选时开启，不再按接口地址或模型名自动开启（原生联网由供应商按次计费） */
class LlmGatewayWebSearchTest {

    private static LlmProvider provider(String url, String model, String customConfig) {
        LlmProvider p = new LlmProvider();
        p.setBaseUrl(url);
        p.setDefaultModel(model);
        p.setCustomConfig(customConfig);
        return p;
    }

    @Test
    void onlyExplicitConfigEnablesNativeWebSearch() {
        assertThat(LlmGatewayService.isWebSearchEnabled(provider("https://relay.example/api/modelConfig/modelLlmModel", "x", null))).isFalse();
        assertThat(LlmGatewayService.isWebSearchEnabled(provider("https://relay.example/v1", "deepseek-v4-flash",
                "{\"headers\":{\"X-Token\":\"t\"}}"))).isFalse();
        assertThat(LlmGatewayService.isWebSearchEnabled(provider("https://relay.example/v1", "deepseek-v4-flash",
                "{\"headers\":{\"X-Token\":\"t\"},\"webSearch\":true}"))).isTrue();
        assertThat(LlmGatewayService.isWebSearchEnabled(provider("https://dashscope.example/v1", "qwen-plus",
                "{\"enable_search\":true}"))).isTrue();
        assertThat(LlmGatewayService.isWebSearchEnabled((LlmProvider) null)).isFalse();
    }
}
