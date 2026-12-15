package com.shimeta.tool;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ToolParamTurnTest {
    @AfterEach
    void clear() {
        ToolParamTurn.clear();
    }

    @Test
    void parseReadsEnabledToolsAndDropsInvalidEntries() {
        String json = """
                [{"name":"mcp_d01__mall_navigate","enabled":true,"config":{"paramBindings":{"device_id":"nav_device","bad key":"x","p":"1bad"}}},
                 {"name":"mcp_off","enabled":false,"config":{"paramBindings":{"device_id":"nav_device"}}},
                 {"name":"time_get_current_time","config":{}}]
                """;
        var result = ToolParamTurn.parse(json);
        assertEquals(Map.of("mcp_d01__mall_navigate", Map.of("device_id", "nav_device")), result);
        assertTrue(ToolParamTurn.parse("not json").isEmpty());
        assertTrue(ToolParamTurn.parse(null).isEmpty());
    }

    @Test
    void hideRemovesBoundParamsFromSchema() {
        ToolParamTurn.begin(Map.of("fn", Map.of("device_id", "nav_device")), Map.of("nav_device", "D03"));
        Map<String, Object> schema = Map.of("type", "object",
                "properties", Map.of("device_id", Map.of("type", "string"), "text", Map.of("type", "string")),
                "required", List.of("device_id", "text"));
        var hidden = ToolParamTurn.hide("FN", schema);
        assertEquals(Map.of("text", Map.of("type", "string")), hidden.get("properties"));
        assertEquals(List.of("text"), hidden.get("required"));
        assertSame(schema, ToolParamTurn.hide("other", schema));
    }

    @Test
    void injectOverridesModelValueAndConvertsType() {
        ToolParamTurn.begin(Map.of("fn", Map.of("device_id", "nav_device", "floor", "floor")),
                Map.of("nav_device", "D03", "floor", "2"));
        Map<String, Object> schema = Map.of("properties", Map.of("floor", Map.of("type", "integer")));
        var args = ToolParamTurn.inject("fn", schema, Map.of("device_id", "D01", "text", "书店"));
        assertEquals("D03", args.get("device_id"));
        assertEquals(2L, args.get("floor"));
        assertEquals("书店", args.get("text"));
        assertTrue(ToolParamTurn.isBound("fn", "device_id"));
        assertFalse(ToolParamTurn.isBound("fn", "text"));
    }

    @Test
    void missingVariableFailsTheCall() {
        ToolParamTurn.begin(Map.of("fn", Map.of("device_id", "nav_device")), Map.of());
        assertTrue(ToolParamTurn.isBound("fn", "device_id"));
        assertThrows(IllegalArgumentException.class, () -> ToolParamTurn.inject("fn", null, Map.of()));
        ToolParamTurn.clear();
        assertFalse(ToolParamTurn.isBound("fn", "device_id"));
    }
}
