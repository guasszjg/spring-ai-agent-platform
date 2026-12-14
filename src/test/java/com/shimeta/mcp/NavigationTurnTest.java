package com.shimeta.mcp;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NavigationTurnTest {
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
