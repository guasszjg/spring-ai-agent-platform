package com.shimeta.tool;

import com.shimeta.config.OutboundUrlValidator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** 联网搜索次数：只在真正调用联网搜索并产生费用时计一次，其它工具和失败的搜索不计 */
class WebSearchQuotaTest {

    private final AgentToolRegistry registry = new AgentToolRegistry("", mock(OutboundUrlValidator.class));
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicInteger searchHits = new AtomicInteger();
    private HttpServer server;

    /** 计数用的假配额：limit 次以内放行，退还时减回去 */
    private static final class CountingQuota implements WebSearchQuota {
        int used;
        int acquired;
        final int limit;

        CountingQuota(int limit) {
            this.limit = limit;
        }

        @Override
        public Grant acquire() {
            acquired++;
            if (used >= limit) {
                return Grant.deny("【联网搜索次数已用完】测试");
            }
            used++;
            return Grant.allow(() -> used--);
        }
    }

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/tools/search", exchange -> {
            searchHits.incrementAndGet();
            byte[] bytes = (status.get() == 200
                    ? "{\"results\":[{\"title\":\"深圳天气\",\"url\":\"https://a.example\",\"snippet\":\"多云\"}]}"
                    : "{\"error\":{\"message\":\"x\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status.get(), bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        registry.deepSeekSearchUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/tools/search";
        registry.setCurrentContextDeepSeekKey("sk-test");
    }

    @AfterEach
    void stop() {
        server.stop(0);
        registry.clearCurrentContext();
    }

    @Test
    void countsEachSuccessfulSearchAndDeniesWhenUsedUp() {
        CountingQuota quota = new CountingQuota(2);
        registry.setWebSearchQuota(quota);

        assertThat(registry.execute("deepseek_web_search", "{\"query\":\"深圳天气\"}")).startsWith("【联网检索结果】");
        assertThat(registry.execute("deepseek_web_search", "{\"query\":\"深圳新闻\"}")).startsWith("【联网检索结果】");
        assertThat(quota.used).isEqualTo(2);

        String denied = registry.execute("deepseek_web_search", "{\"query\":\"第三次\"}");
        assertThat(denied).startsWith("【联网搜索次数已用完】");
        assertThat(searchHits.get()).as("用完后不再请求外部搜索接口").isEqualTo(2);
    }

    @Test
    void failedOrFreeSearchesAreRefunded() {
        CountingQuota quota = new CountingQuota(5);
        registry.setWebSearchQuota(quota);

        status.set(500);
        assertThat(registry.execute("deepseek_web_search", "{\"query\":\"深圳天气\"}")).startsWith("【联网检索提示】");
        assertThat(registry.execute("deepseek_web_search", "{\"query\":\"\"}")).startsWith("【联网检索提示】");
        // 博查没有 Key / 模拟通道：没有产生费用
        assertThat(registry.execute("bocha_web_search", "{\"query\":\"天气\"}")).startsWith("【联网检索插件】");
        assertThat(registry.execute("bocha_web_search", "{\"query\":\"天气\",\"apiKey\":\"mock\"}")).startsWith("【联网检索结果 (模拟通道)】");

        assertThat(quota.acquired).isEqualTo(4);
        assertThat(quota.used).as("全部退还").isZero();
    }

    @Test
    void otherToolsAndDisabledSearchToolsAreNotCounted() {
        CountingQuota quota = new CountingQuota(0);
        registry.setWebSearchQuota(quota);

        assertThat(registry.execute("time_get_current_time", "{}")).contains("当前系统时间查询成功");
        registry.setDisabledPlatformTools(Set.of("deepseek_web_search"));
        assertThat(registry.execute("deepseek_web_search", "{\"query\":\"深圳\"}")).contains("已在平台工具管理中停用");
        assertThat(quota.acquired).isZero();
    }

    @Test
    void withoutQuotaNothingIsLimited() {
        registry.setWebSearchQuota(null);
        assertThat(registry.execute("deepseek_web_search", "{\"query\":\"深圳天气\"}")).startsWith("【联网检索结果】");
        assertThat(searchHits.get()).isEqualTo(1);
    }

    @Test
    void clearContextDropsTheQuota() {
        CountingQuota quota = new CountingQuota(0);
        registry.setWebSearchQuota(quota);
        registry.clearCurrentContext();
        registry.setCurrentContextDeepSeekKey("sk-test");
        assertThat(registry.execute("deepseek_web_search", "{\"query\":\"深圳天气\"}")).startsWith("【联网检索结果】");
        assertThat(quota.acquired).isZero();
    }
}
