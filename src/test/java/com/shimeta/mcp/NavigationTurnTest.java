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
