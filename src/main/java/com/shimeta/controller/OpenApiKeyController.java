package com.shimeta.controller;

import com.shimeta.model.ApiResponse;
import com.shimeta.model.CreateOpenApiKeyRequest;
import com.shimeta.model.OpenApiKey;
import com.shimeta.model.UpdateOpenApiKeyRequest;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.OpenApiKeyService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.shimeta.repository.UsageDailyRepository;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/open-api-keys")
public class OpenApiKeyController {

    private final OpenApiKeyService openApiKeyService;

    private final UsageDailyRepository usage;

    public OpenApiKeyController(OpenApiKeyService openApiKeyService, UsageDailyRepository usage) {
        this.usage = usage;
        this.openApiKeyService = openApiKeyService;
    }

    @GetMapping
    public ResponseEntity<ApiResponse<List<Map<String, Object>>>> list() {
        var keys = openApiKeyService.listForActor(CurrentActor.get());
        LocalDate today = LocalDate.now();
        long resetAt = today.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        Map<String, Long> totals = new HashMap<>();
        Map<String, String> ownerRoles = new HashMap<>();
        if (!keys.isEmpty()) {
            for (var row : usage.tokensByKey(keys.stream().map(OpenApiKey::getId).toList(), today))
                totals.put(row.getApiKeyId(), row.getTokens());
            ownerRoles = openApiKeyService.ownerRoles(keys.stream().map(OpenApiKey::getOwnerId).toList());
        }
        Map<String, String> resolvedRoles = ownerRoles;
        var list = keys.stream().map(key -> {
            var view = openApiKeyService.toView(key);
            view.put("todayTokens", totals.getOrDefault(key.getId(), 0L));
            view.put("quotaResetAtMs", resetAt);
            view.put("ownerRole", resolvedRoles.getOrDefault(key.getOwnerId(), ""));
            return view;
        }).toList();
        return ResponseEntity.ok(ApiResponse.ok(list));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<Map<String, Object>>> create(@RequestBody CreateOpenApiKeyRequest request) {
        try {
            return ResponseEntity.status(HttpStatus.CREATED)
                    .body(ApiResponse.ok("凭证已创建，明文仅显示一次", openApiKeyService.create(request, CurrentActor.get())));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/{id}")
    public ResponseEntity<ApiResponse<Map<String, Object>>> update(@PathVariable String id,
            @RequestBody UpdateOpenApiKeyRequest request) {
        try {
            var key = openApiKeyService.update(id, request, CurrentActor.get());
            return ResponseEntity.ok(ApiResponse.ok("凭证配置已更新，原 Key 保持不变", openApiKeyService.toView(key)));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/{id}/quota")
    public ResponseEntity<ApiResponse<Map<String, Object>>> quota(@PathVariable String id,
            @RequestBody Map<String, Object> body) {
        try {
            Object value = body.get("dailyTokenQuota");
            if (!(value instanceof Integer || value instanceof Long))
                throw new IllegalArgumentException("每日 Token 配额必须是整数，0 表示不限额");
            var key = openApiKeyService.updateQuota(id, ((Number) value).longValue(), CurrentActor.get());
            return ResponseEntity.ok(ApiResponse.ok(openApiKeyService.toView(key)));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/{id}/expiry")
    public ResponseEntity<ApiResponse<Map<String, Object>>> expiry(@PathVariable String id,
            @RequestBody Map<String, String> body) {
        try {
            var key = openApiKeyService.updateExpiry(id, body.get("expiresAt"), CurrentActor.get());
            return ResponseEntity.ok(ApiResponse.ok(openApiKeyService.toView(key)));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PutMapping("/{id}/status")
    public ResponseEntity<ApiResponse<Map<String, Object>>> status(@PathVariable String id, @RequestBody Map<String, String> body) {
        try {
            OpenApiKey key = openApiKeyService.updateStatus(id, body.get("status"), CurrentActor.get());
            return ResponseEntity.ok(ApiResponse.ok(openApiKeyService.toView(key)));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @PostMapping("/{id}/rotate")
    public ResponseEntity<ApiResponse<Map<String, Object>>> rotate(
            @PathVariable String id,
            @RequestBody(required = false) Map<String, Object> body) {
        try {
            Integer graceHours = body != null && body.get("graceHours") != null
                    ? Integer.parseInt(String.valueOf(body.get("graceHours")))
                    : 24;
            return ResponseEntity.ok(ApiResponse.ok("凭证已平滑轮换，旧凭证进入宽限期",
                    openApiKeyService.rotate(id, graceHours, CurrentActor.get())));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<ApiResponse<Void>> delete(@PathVariable String id) {
        try {
            openApiKeyService.delete(id, CurrentActor.get());
            return ResponseEntity.ok(ApiResponse.ok("凭证已删除，对应密钥立即失效", null));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }
}
