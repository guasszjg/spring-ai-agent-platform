package com.shimeta.service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 问路时上一轮给出的候选（只在内存里，2 分钟过期，和问路服务一致）。
 * 键包含智能体、流程版本、终端起点和会话，换任何一项都要重新查询。
 */
final class WorkflowCandidates {

    static final long TTL_MS = 2 * 60 * 1000L;
    static final int MAX_KEYS = 10_000;

    private record Item(int count, String tool, long expiresAt) {
    }

    private final Map<String, Item> items = new ConcurrentHashMap<>();

    void put(String key, int count, String navigateTool) {
        if (items.size() >= MAX_KEYS) {
            long now = System.currentTimeMillis();
            items.values().removeIf(i -> i.expiresAt() < now);
            if (items.size() >= MAX_KEYS) {
                return;
            }
        }
        items.put(key, new Item(count, navigateTool, System.currentTimeMillis() + TTL_MS));
    }

    /** 有效的候选数量；没有返回 0 */
    int count(String key) {
        Item item = items.get(key);
        if (item == null || item.expiresAt() < System.currentTimeMillis()) {
            items.remove(key);
            return 0;
        }
        return item.count();
    }

    void remove(String key) {
        items.remove(key);
    }

    /** 整句就是在选序号：「第二家」「选2」「就第一个吧」。返回从 0 开始的序号，不是选择返回 -1 */
    private static final Pattern CHOICE = Pattern.compile(
            "^(?:那?就|我(?:要|想)?|要|选|去|选择)*(?:选|去)?(?:第)?\\s*([0-9]{1,2}|[一二三四五六七八九十两])\\s*(?:个|家|间|号)?(?:吧|呢|啦|那个|那家)*[。.！!]?$");

    static int choice(String message) {
        if (message == null) {
            return -1;
        }
        Matcher m = CHOICE.matcher(message.strip());
        if (!m.matches()) {
            return -1;
        }
        String n = m.group(1);
        int value = n.chars().allMatch(Character::isDigit) ? Integer.parseInt(n)
                : "两".equals(n) ? 2 : "一二三四五六七八九十".indexOf(n) + 1;
        return value - 1;
    }
}