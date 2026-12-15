package com.shimeta.mcp;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NavigationTurnTest {
    @Test void modelCannotSupplyInternalIdentifiers() {
        var args = Map.<String,Object>of("device_id","D01","session_id","fake","text","书店");
        try (var turn = new NavigationTurn(new NavigationTurn.Binding("D02","trusted"))) {
            var actual = NavigationTurn.arguments("mall_navigate",args);
            assertEquals("D02",actual.get("device_id"));
            assertEquals("trusted",actual.get("session_id"));
            assertFalse(NavigationTurn.permitted("mall_get_devices"));
            assertSame(args,NavigationTurn.arguments("unrelated",args));
            var schema = Map.<String,Object>of("required", java.util.List.of("device_id","text"), "properties",args);
            var spec = new McpToolSpec("f","s","n","mall_navigate","t","d",schema,true);
            var result = NavigationTurn.parameters(spec);
            assertEquals(java.util.List.of("text"),result.get("required"));
            assertEquals(Map.of("text","书店"),result.get("properties"));
        }
        try (var turn = new NavigationTurn(new NavigationTurn.Binding(null,null))) {
            assertFalse(NavigationTurn.permitted("mall_navigate"));
            assertTrue(NavigationTurn.permitted("other_tool"));
        }
    }

    @Test void variableDeviceAllowedWhenCredentialUnbound() {
        String base = "http://nav.test";
        var args = Map.<String,Object>of("device_id","D05","text","书店");
        try (var turn = new NavigationTurn(new NavigationTurn.Binding(null,"s1"))) {
            assertFalse(NavigationTurn.permitted("mall_navigate"));
            assertTrue(NavigationTurn.permitted("mall_navigate", true));
            assertFalse(NavigationTurn.permitted("mall_get_devices", true));
            var actual = NavigationTurn.arguments("mall_navigate", args, true);
            assertEquals("D05", actual.get("device_id"));
            assertEquals("s1", actual.get("session_id"));
            NavigationTurn.capture(base,"mall_navigate",Map.of("state","guiding","device_id","D05","poi_id","S1",
                    "destination","书店","map_url",base+"/api/svg?device=D05&poi=S1"));
            assertEquals("D05", turn.card().deviceId());
            NavigationTurn.capture(base,"mall_navigate",Map.of("state","guiding","device_id","D01","poi_id","S1",
                    "destination","书店","map_url",base+"/api/svg?device=D01&poi=S1"));
            assertNull(turn.card());
        }
        // 凭证绑定的起点优先于变量
        try (var turn = new NavigationTurn(new NavigationTurn.Binding("D02","s2"))) {
            assertEquals("D02", NavigationTurn.arguments("mall_navigate", args, true).get("device_id"));
        }
        // 调试页：变量提供起点时带上调试会话
        try (var turn = new NavigationTurn()) {
            NavigationTurn.consoleSession("console-1");
            assertEquals("console-1", NavigationTurn.arguments("mall_navigate", args, true).get("session_id"));
            assertNull(NavigationTurn.arguments("mall_navigate", args, false).get("session_id"));
        }
    }

    @Test void allowOnlyBoundMapAndClearOnNewTurnOrAmbiguity() {
        String base = "http://nav.test";
        var data = Map.of("state","guiding","device_id","D01","poi_id","S109","destination","前檐书店",
                "map_url",base+"/api/svg?device=D01&poi=S109");
        try (var turn = new NavigationTurn()) {
            NavigationTurn.capture("http://other.test","mall_navigate",data);
            assertNull(turn.card());
            NavigationTurn.capture(base,"mall_navigate",data);
            assertEquals("S109",turn.card().poiId());
            NavigationTurn.capture(base,"mall_select",Map.of("state","disambiguate"));
            assertNull(turn.card());
            NavigationTurn.capture(base,"mall_select",data);
            assertNotNull(turn.card());
        }
        try (var turn = new NavigationTurn()) {
            assertNull(turn.card());
        }
    }
}
