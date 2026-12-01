package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SystemInfoControllerTest {

    @Test
    @SuppressWarnings("unchecked")
    void returnsBuildVersionAndShanghaiFormattedBuildTime() {
        Properties props = new Properties();
        props.setProperty("artifact", "spring-ai-agent-platform");
        props.setProperty("version", "1.5.0");
        props.setProperty("time", "2026-12-01T05:20:05Z");
        BuildProperties buildProperties = new BuildProperties(props);

        ObjectProvider<BuildProperties> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(buildProperties);

        SystemInfoController controller = new SystemInfoController(provider);
        ResponseEntity<ApiResponse<Map<String, Object>>> resp = controller.version();

        assertEquals(200, resp.getStatusCode().value());
        assertNotNull(resp.getBody());
        assertTrue(resp.getBody().isSuccess());
        Map<String, Object> data = resp.getBody().getData();
        assertEquals("AgentMatrix", data.get("name"));
        assertEquals("1.5.0", data.get("version"));
        assertEquals("2026-12-01 13:20:05", data.get("buildTimeFormatted"));
        assertNotNull(data.get("startedAtFormatted"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void fallsBackGracefullyWithoutBuildProperties() {
        ObjectProvider<BuildProperties> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);

        SystemInfoController controller = new SystemInfoController(provider);
        ResponseEntity<ApiResponse<Map<String, Object>>> resp = controller.version();

        assertEquals(200, resp.getStatusCode().value());
        Map<String, Object> data = resp.getBody().getData();
        assertEquals("dev", data.get("version"));
        assertEquals("开发模式（未打包）", data.get("buildTimeFormatted"));
    }
}
