package com.shimeta.mcp;

import java.util.Map;
import java.util.Set;

/** One navigation result per synchronous chat turn. Never accept a URL from model output. */
public final class NavigationTurn implements AutoCloseable {
    public record MapCard(String deviceId, String poiId, String destination, String summary, String mapUrl) {}
    private static final ThreadLocal<NavigationTurn> ACTIVE = new ThreadLocal<>();
    private static final Set<String> TOOLS = Set.of("mall_navigate", "mall_select", "mall_step", "mall_set_profile");
    private final NavigationTurn previous;
    private MapCard card;

    public NavigationTurn() {
        previous = ACTIVE.get();
        ACTIVE.set(this);
    }

    public MapCard card() { return card; }

    static void capture(String base, String tool, Object content) {
        NavigationTurn turn = ACTIVE.get();
        if (turn == null || base == null || base.isBlank() || !TOOLS.contains(tool)) return;
        turn.card = null;
        if (!(content instanceof Map<?,?> data) || !"guiding".equals(data.get("state"))) return;
        if (!(data.get("device_id") instanceof String device) || !device.matches("[A-Za-z0-9_-]{1,64}")
                || !(data.get("poi_id") instanceof String poi) || !poi.matches("[A-Za-z0-9_-]{1,64}")
                || !(data.get("destination") instanceof String name) || name.isBlank()) return;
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
