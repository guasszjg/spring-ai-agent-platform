package com.shimeta.service.tool;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话里近期调用过的工具（只在内存里，有效期 15 分钟）。用于「先有结果才可用」的工具：
 * 比如「选第二家」只有本会话刚调用过搜索、出了候选才加载。
 * 键按智能体 + 终端会话（开放接口）或 账号 + 会话（调试页）区分，不同访客、不同终端不串用；
 * 只凭设备号、没有会话标识时不记录。
 */
public final class ToolSessionStore {

    static final long TTL_MS = 15 * 60 * 1000L;
    static final int MAX_KEYS = 20000;

    private record Item(Set<String> tools, long expiresAt) {
    }

    private static final Map<String, Item> STORE = new ConcurrentHashMap<>();

    private ToolSessionStore() {
    }

    public static Set<String> recent(String key) {
        if (key == null) {
            return Set.of();
        }
        Item it = STORE.get(key);
        if (it == null || it.expiresAt() < System.currentTimeMillis()) {
            if (it != null) {
                STORE.remove(key, it);
            }
            return Set.of();
        }
        return it.tools();
    }

    /** 记下本轮调用过的工具（覆盖上一轮：候选、路线以最近一次为准） */
    public static void record(String key, Set<String> called) {
        if (key == null || called == null || called.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (STORE.size() >= MAX_KEYS) {
            for (Iterator<Map.Entry<String, Item>> i = STORE.entrySet().iterator(); i.hasNext(); ) {
                if (i.next().getValue().expiresAt() < now) {
                    i.remove();
                }
            }
            if (STORE.size() >= MAX_KEYS) {
                return;
            }
        }
        STORE.put(key, new Item(Set.copyOf(new LinkedHashSet<>(called)), now + TTL_MS));
    }

    /** 测试用 */
    static void clear() {
        STORE.clear();
    }
}
