package com.shimeta.mcp;

import java.util.Map;

/** 测试辅助：模拟导航工具返回了结构化结果 */
public final class NavigationTurnTestAccess {
    private NavigationTurnTestAccess() {
    }

    public static void capture(String base, String tool, Map<String, Object> content) {
        NavigationTurn.arguments(tool, Map.of("device_id", String.valueOf(content.get("device_id"))), true);
        NavigationTurn.capture(base, tool, content);
    }
}