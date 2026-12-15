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

    public NavigationTurn() { this(null); }

    public NavigationTurn(Binding binding) {
        this.binding = binding;
        previous = ACTIVE.get();
        ACTIVE.set(this);
    }

    public MapCard card() { return card; }

    public static boolean permitted(String tool) {
        NavigationTurn turn = ACTIVE.get();
        if (turn == null || turn.binding == null) return true;
        if ("mall_get_devices".equals(tool)) return false;
        return !TOOLS.contains(tool) || turn.binding.device() != null;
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

    static Map<String,Object> arguments(String tool, Map<String,Object> args) {
        NavigationTurn turn = ACTIVE.get();
        if (!permitted(tool)) throw new IllegalStateException("未授权导航工具");
        if (turn == null || !TOOLS.contains(tool)) return args;
        turn.card = null;
        var copy = new java.util.LinkedHashMap<>(args);
        copy.remove("session_id");
        if (turn.binding != null) {
            copy.put("device_id",turn.binding.device());
            copy.put("session_id",turn.binding.session());
        }
        return copy;
    }

    static void capture(String base, String tool, Object content) {
        NavigationTurn turn = ACTIVE.get();
        if (turn == null || base == null || base.isBlank() || !TOOLS.contains(tool)) return;
        turn.card = null;
        if (!(content instanceof Map<?,?> data) || !"guiding".equals(data.get("state"))) return;
        if (!(data.get("device_id") instanceof String device) || !device.matches("[A-Za-z0-9_-]{1,64}")
                || !(data.get("poi_id") instanceof String poi) || !poi.matches("[A-Za-z0-9_-]{1,64}")
                || !(data.get("destination") instanceof String name) || name.isBlank()) return;
        if (turn.binding != null && !device.equals(turn.binding.device())) return;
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
