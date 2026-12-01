package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.security.CurrentActor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 平台版本与构建元信息接口（只暴露非敏感的版本号、编译时间与启动时间，供控制台与登录页展示）。
 */
@RestController
@RequestMapping("/api/system")
public class SystemInfoController {

    private static final ZoneId DISPLAY_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter FULL_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(DISPLAY_ZONE);

    private final BuildProperties buildProperties;
    private final Instant startedAt = Instant.now();

    public SystemInfoController(ObjectProvider<BuildProperties> buildPropertiesProvider) {
        this.buildProperties = buildPropertiesProvider != null ? buildPropertiesProvider.getIfAvailable() : null;
    }

    @GetMapping("/version")
    public ResponseEntity<ApiResponse<Map<String, Object>>> version() {
        CurrentActor actor = CurrentActor.get();
        if (actor != null && !actor.isSuperAdmin()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("仅超级管理员可查看平台版本与构建信息"));
        }
        String version = resolveVersion();
        String artifact = buildProperties != null && buildProperties.getArtifact() != null
                ? buildProperties.getArtifact()
                : "spring-ai-agent-platform";
        Instant buildTime = buildProperties != null ? buildProperties.getTime() : null;

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("name", "AgentMatrix");
        data.put("artifact", artifact);
        data.put("version", version);
        data.put("buildTime", buildTime != null ? buildTime.toString() : null);
        data.put("buildTimeFormatted", buildTime != null ? FULL_FORMATTER.format(buildTime) : "开发模式（未打包）");
        data.put("startedAt", startedAt.toString());
        data.put("startedAtFormatted", FULL_FORMATTER.format(startedAt));
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    private String resolveVersion() {
        if (buildProperties != null && buildProperties.getVersion() != null && !buildProperties.getVersion().isBlank()) {
            return buildProperties.getVersion();
        }
        Package pkg = SystemInfoController.class.getPackage();
        if (pkg != null && pkg.getImplementationVersion() != null && !pkg.getImplementationVersion().isBlank()) {
            return pkg.getImplementationVersion();
        }
        return "dev";
    }
}
