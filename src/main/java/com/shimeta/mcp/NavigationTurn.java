package com.shimeta.mcp;

import java.util.Map;
import java.util.Set;

/** One navigation result per synchronous chat turn. Never accept a URL from model output. */
public final class NavigationTurn implements AutoCloseable {
    public record MapCard(String deviceId, String poiId, String destination, String summary, String mapUrl) {}

    private static final ThreadLocal<NavigationTurn> ACTIVE = new ThreadLocal<>();
    private static final Set<String> TOOLS = Set.of("mall_navigate", "mall_select", "mall_step", "mall_set_profile");

    /** null binding = console, null device within a binding = unbound public API. */
    public record Binding(String device, String session) {}

    private final Binding binding;
    private final NavigationTurn previous;
    private MapCard card;
    /** 本轮最后一次导航工具返回的结构化结果（state、options、speak 等）；调用失败时为空 */
    private Map<?, ?> data;
    /** 调试页：起点来自变量时给 MCP 的会话标识（调试页没有凭证会话） */
    private String consoleSession;
    /** 本轮实际调用用的起点，用于核对返回的地图 */
    private String device;

    public NavigationTurn() { this(null); }

    public NavigationTurn(Binding binding) {
        this.binding = binding;
        previous = ACTIVE.get();
        ACTIVE.set(this);
    }

    public MapCard card() { return card; }
    public Map<?, ?> data() { return data; }
    public static NavigationTurn current() { return ACTIVE.get(); }

    public static boolean permitted(String tool) { return permitted(tool, false); }

    /** deviceBound：智能体把该工具的 device_id 绑定到了变量，起点由变量提供 */
    public static boolean permitted(String tool, boolean deviceBound) {
        NavigationTurn turn = ACTIVE.get();
        if (turn == null || turn.binding == null) return true;
        if ("mall_get_devices".equals(tool)) return false;
        return !TOOLS.contains(tool) || turn.binding.device() != null || deviceBound;
    }

    /** Internal parameters are absent from the model schema, including on streaming calls. */
    public static Map<String,Object> parameters(McpToolSpec spec) {
        NavigationTurn turn = ACTIVE.get();
        var schema = spec.inputSchema();
        if (turn == null || !TOOLS.contains(spec.toolName()) || schema == null) return schema;
        var hidden = turn.binding == null ? Set.of("session_id") : Set.of("device_id","session_id");
        var copy = new java.util.LinkedHashMap<>(schema);
        if (schema.get("properties") instanceof Map<?,?> props) {
            var fields = new java.util.LinkedHashMap<>(props);
            hidden.forEach(fields::remove);
            copy.put("properties",fields);
        }
        if (schema.get("required") instanceof java.util.List<?> required)
            copy.put("required",required.stream().filter(k -> !hidden.contains(k)).toList());
        return copy;
    }

    public static void consoleSession(String session) {
        NavigationTurn turn = ACTIVE.get();
        if (turn != null) turn.consoleSession = session;
    }

    static Map<String,Object> arguments(String tool, Map<String,Object> args) { return arguments(tool, args, false); }

    /** 凭证绑定的起点优先于变量；变量提供的 device_id 已由 ToolParamTurn 填进 args */
    static Map<String,Object> arguments(String tool, Map<String,Object> args, boolean deviceBound) {
        NavigationTurn turn = ACTIVE.get();
        if (!permitted(tool, deviceBound)) throw new IllegalStateException("未授权导航工具");
        if (turn == null || !TOOLS.contains(tool)) return args;
        turn.card = null;
        turn.data = null;
        var copy = new java.util.LinkedHashMap<>(args);
        copy.remove("session_id");
        if (turn.binding != null) {
            if (turn.binding.device() != null) copy.put("device_id",turn.binding.device());
            if (turn.binding.session() != null) copy.put("session_id",turn.binding.session());
        } else if (deviceBound && turn.consoleSession != null) {
            copy.put("session_id",turn.consoleSession);
        }
        turn.device = copy.get("device_id") instanceof String d ? d : null;
        return copy;
    }

    static void capture(String base, String tool, Object content) {
        NavigationTurn turn = ACTIVE.get();
        if (turn == null || base == null || base.isBlank() || !TOOLS.contains(tool)) return;
        turn.card = null;
        turn.data = content instanceof Map<?,?> raw ? raw : null;
        if (!(content instanceof Map<?,?> data) || !"guiding".equals(data.get("state"))) return;
        if (!(data.get("device_id") instanceof String device) || !device.matches("[A-Za-z0-9_-]{1,64}")
                || !(data.get("poi_id") instanceof String poi) || !poi.matches("[A-Za-z0-9_-]{1,64}")
                || !(data.get("destination") instanceof String name) || name.isBlank()) return;
        if (turn.binding != null && !device.equals(turn.device)) return;
        String url = base + "/api/svg?device=" + device + "&poi=" + poi
                + ("wheelchair".equals(data.get("profile")) ? "&wheelchair=1" : "");
        if (!url.equals(data.get("map_url"))) return;
        turn.card = new MapCard(device, poi, name, data.get("summary") instanceof String summary ? summary : "", url);
    }

    @Override public void close() {
        if (previous == null) ACTIVE.remove();
        else ACTIVE.set(previous);
    }
}
