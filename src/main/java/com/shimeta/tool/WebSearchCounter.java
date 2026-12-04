package com.shimeta.tool;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 统计一次对话里真正产生费用的联网搜索次数（博查 / DeepSeek 联网搜索工具），用于告诉调用方这次回答有没有联网。
 * 可以包一层次数限制（接入终端的设备管控）：被限制时不计数，搜索失败退还时计数也减回去。
 * 模型通道自带的原生联网由供应商完成，平台看不到，不在这个次数里
 */
public class WebSearchCounter implements WebSearchQuota {

    private final WebSearchQuota limit;
    private final AtomicInteger count = new AtomicInteger();

    /** @param limit 次数限制，可以为空（只统计、不限制） */
    public WebSearchCounter(WebSearchQuota limit) {
        this.limit = limit;
    }

    @Override
    public Grant acquire() {
        Grant inner = limit != null ? limit.acquire() : Grant.allow(() -> { });
        if (!inner.allowed()) {
            return inner;
        }
        count.incrementAndGet();
        return Grant.allow(() -> {
            count.decrementAndGet();
            inner.refund().run();
        });
    }

    /** 本次对话成功完成的联网搜索次数 */
    public int count() {
        return Math.max(0, count.get());
    }
}
