package com.shimeta.service;

import com.shimeta.model.OpenApiKey;
import com.shimeta.model.UserRole;
import com.shimeta.repository.AgentRepository;
import com.shimeta.repository.OpenApiKeyRepository;
import com.shimeta.repository.UserRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 平台管理的凭证（分享链接）不出现在凭证列表里，也不能手动操作 */
class OpenApiKeyManagedTest {

    private final OpenApiKeyRepository repo = mock(OpenApiKeyRepository.class);
    private final OpenApiKeyService service = new OpenApiKeyService(repo, mock(UserRepository.class),
            mock(AgentRepository.class), mock(AuditRecorder.class), mock(OwnerNameResolver.class));

    @Test
    void legacyKeyOriginDoesNotOverrideAgentVariable() {
        var k = key("k1", null);
        k.setNavigationDeviceId("D02");
        assertThat(OpenChatService.fixedNavigationOrigin(k)).isNull();
    }

    @Test
    void onlyAdminCanBindValidShareOriginsAndUnbind() {
        var k = key("k1", OpenApiKeyService.MANAGED_BY_SHARE_LINK);
        k.setScopes(List.of("chat"));
        var admin = new CurrentActor("u1", "admin", UserRole.SUPER_ADMIN);
        when(repo.findById("k1")).thenReturn(Optional.of(k));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        assertThatThrownBy(() -> service.setManagedNavigationDevice("k1", "D01", new CurrentActor("u1", "d", UserRole.DEVELOPER)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.setManagedNavigationDevice("k1", "D01&poi=x", admin))
                .isInstanceOf(IllegalArgumentException.class);
        service.setManagedNavigationDevice("k1", "D01", admin);
        assertThat(OpenChatService.fixedNavigationOrigin(k)).isEqualTo("D01");
        service.setManagedNavigationDevice("k1", "", admin);
        assertThat(OpenChatService.fixedNavigationOrigin(k)).isNull();
    }

    @Test
    void renewExpiredKeyWithoutChangingIdentityOrStatus() {
        var k = key("k1", null);
        k.setStatus("ACTIVE");
        k.setExpiresAt(java.time.LocalDateTime.now().minusDays(1));
        k.setKeyHash("unchanged");
        var owner = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
        when(repo.findById("k1")).thenReturn(Optional.of(k));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var end = java.time.Instant.now().plusSeconds(604800).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        service.updateExpiry("k1", end.toString(), owner);
        assertThat(service.toView(k).get("effectiveExpiryMs")).isEqualTo(end.toEpochMilli());
        assertThat(k.getKeyHash()).isEqualTo("unchanged");
        k.setStatus("DISABLED");
        service.updateExpiry("k1", "permanent", owner);
        assertThat(k.getExpiresAt()).isNull();
        assertThat(k.getStatus()).isEqualTo("DISABLED");
        k.setStatus("ROTATING");
        k.setGraceExpiresAt(java.time.LocalDateTime.now().plusHours(1));
        k.setExpiresAt(java.time.LocalDateTime.now().plusDays(2));
        assertThat(service.toView(k).get("effectiveExpiryMs")).isEqualTo(
                k.getGraceExpiresAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());
    }

    @Test
    void rejectInvalidOrUnauthorizedExpiryUpdates() {
        var k = key("k1", null);
        var owner = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
        when(repo.findById("k1")).thenReturn(Optional.of(k));
        k.setStatus("ACTIVE");
        for (String value : new String[]{null, "", "invalid", "2000-01-01T00:00"})
            assertThatThrownBy(() -> service.updateExpiry("k1", value, owner)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.updateExpiry("k1", "permanent",
                new CurrentActor("u2", "other", UserRole.DEVELOPER))).isInstanceOf(IllegalStateException.class);
        for (String status : List.of("ROTATING", "REVOKED")) {
            k.setStatus(status);
            assertThatThrownBy(() -> service.updateExpiry("k1", "permanent", owner)).isInstanceOf(IllegalArgumentException.class);
        }
        k.setManagedBy(OpenApiKeyService.MANAGED_BY_SHARE_LINK);
        assertThatThrownBy(() -> service.updateExpiry("k1", "permanent", owner)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void quotaCanChangeWithoutRotatingOrResettingUsage() {
        var k = key("k1", null);
        k.setStatus("ACTIVE");
        k.setKeyHash("same");
        k.setDailyTokenQuota(120000L);
        var owner = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
        when(repo.findById("k1")).thenReturn(Optional.of(k));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var usage = mock(com.shimeta.repository.UsageDailyRepository.class);
        when(usage.getTodayTokensByKey("k1", java.time.LocalDate.now())).thenReturn(125000L);
        var guard = new com.shimeta.security.quota.QuotaGuard(usage);
        var ctx = new com.shimeta.security.OpenApiContext("test", k, new com.shimeta.model.AppUser(), "127.0.0.1");
        assertThat(guard.checkQuota(ctx).allowed()).isFalse();
        service.updateQuota("k1", 200000L, owner);
        assertThat(guard.checkQuota(ctx).allowed()).isTrue();
        service.updateQuota("k1", 125000L, owner);
        assertThat(guard.checkQuota(ctx).allowed()).isFalse();
        service.updateQuota("k1", 0L, owner);
        assertThat(k.getDailyTokenQuota()).isNull();
        assertThat(guard.checkQuota(ctx).allowed()).isTrue();
        assertThat(k.getKeyHash()).isEqualTo("same");
        for (Long n : new Long[]{null, -1L, Long.MAX_VALUE})
            assertThatThrownBy(() -> service.updateQuota("k1", n, owner)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.updateQuota("k1", 0L, new CurrentActor("u2", "other", UserRole.DEVELOPER)))
                .isInstanceOf(IllegalStateException.class);
        k.setStatus("ROTATING");
        assertThatThrownBy(() -> service.updateQuota("k1", 0L, owner)).isInstanceOf(IllegalArgumentException.class);
        k.setManagedBy(OpenApiKeyService.MANAGED_BY_SHARE_LINK);
        assertThatThrownBy(() -> service.updateQuota("k1", 0L, owner)).isInstanceOf(IllegalStateException.class);
    }

    private static OpenApiKey key(String id, String managedBy) {
        OpenApiKey k = new OpenApiKey();
        k.setId(id);
        k.setOwnerId("u1");
        k.setManagedBy(managedBy);
        return k;
    }

    @Test
    @DisplayName("列表里没有分享链接的内部凭证；按 ID 也不能修改它")
    void managedKeysAreHidden() {
        CurrentActor admin = new CurrentActor("u1", "admin", UserRole.SUPER_ADMIN);
        when(repo.findAllByOrderByCreatedAtDesc()).thenReturn(List.of(key("k1", null), key("k2", "SHARE_LINK")));
        when(repo.findById("k2")).thenReturn(Optional.of(key("k2", "SHARE_LINK")));

        assertThat(service.listForActor(admin)).extracting(OpenApiKey::getId).containsExactly("k1");
        assertThatThrownBy(() -> service.requireOwned("k2", admin)).hasMessageContaining("平台自动管理");
    }

    @Test
    @DisplayName("内部凭证只有 chat 权限、只能调用一个智能体，明文不返回")
    void createsNarrowManagedKey() {
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        OpenApiKey k = service.createManagedChatKey("u1", "u1", 1, "a1", "分享链接「演示」", "SHARE_LINK");

        assertThat(k.getScopes()).containsExactly("chat");
        assertThat(k.getAgentScope()).containsExactly("a1");
        assertThat(k.getManagedBy()).isEqualTo("SHARE_LINK");
        assertThat(k.getKeyHash()).hasSize(64);
        assertThat(k.getKeyPrefix()).startsWith("managed-");
    }

    @Test
    @DisplayName("编辑凭证可原地修改名称、权限、智能体范围、配额与有效期，保持原 Key 不变")
    void updateKeyInPlacePreservesIdentityAndAudits() {
        var userRepo = mock(UserRepository.class);
        var audit = mock(AuditRecorder.class);
        var svc = new OpenApiKeyService(repo, userRepo, mock(AgentRepository.class), audit, mock(OwnerNameResolver.class));

        var ownerUser = new com.shimeta.model.AppUser();
        ownerUser.setId("u1");
        ownerUser.setRole(UserRole.DEVELOPER.getCode());
        when(userRepo.findById("u1")).thenReturn(Optional.of(ownerUser));

        var k = key("k1", null);
        k.setName("旧名称");
        k.setKeyHash("hash-keep");
        k.setKeyPrefix("sk-live-12345678");
        k.setStatus("ACTIVE");
        k.setScopes(List.of("chat"));
        k.setAgentScope(List.of("a1"));
        k.setDailyTokenQuota(50000L);
        var origExpiry = java.time.LocalDateTime.now().plusDays(10).withNano(0);
        k.setExpiresAt(origExpiry);
        when(repo.findById("k1")).thenReturn(Optional.of(k));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        var actor = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
        var req = new com.shimeta.model.UpdateOpenApiKeyRequest();
        req.setName("  新名称  ");
        req.setScopes(List.of("chat", "agents:read", "chat"));
        req.setAgentScope(List.of("a1", "a2", "a1"));
        req.setDailyTokenQuota(100000L);
        req.setExpiresAt("keep");

        var saved = svc.update("k1", req, actor);
        assertThat(saved.getName()).isEqualTo("新名称");
        assertThat(saved.getScopes()).containsExactly("chat", "agents:read");
        assertThat(saved.getAgentScope()).containsExactly("a1", "a2");
        assertThat(saved.getDailyTokenQuota()).isEqualTo(100000L);
        assertThat(saved.getExpiresAt()).isEqualTo(origExpiry);
        assertThat(saved.getKeyHash()).isEqualTo("hash-keep");
        assertThat(saved.getKeyPrefix()).isEqualTo("sk-live-12345678");
        assertThat(saved.getStatus()).isEqualTo("ACTIVE");
        org.mockito.Mockito.verify(audit).record(
                org.mockito.ArgumentMatchers.eq("key.update"),
                org.mockito.ArgumentMatchers.eq("API_KEY"),
                org.mockito.ArgumentMatchers.eq("k1"),
                org.mockito.ArgumentMatchers.eq("SUCCESS"),
                org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.eq("HIGH"),
                org.mockito.ArgumentMatchers.contains("权限"));

        // 设为永久有效与不限配额
        var clearReq = new com.shimeta.model.UpdateOpenApiKeyRequest();
        clearReq.setDailyTokenQuota(0L);
        clearReq.setExpiresAt("permanent");
        svc.update("k1", clearReq, actor);
        assertThat(k.getDailyTokenQuota()).isNull();
        assertThat(k.getExpiresAt()).isNull();
    }

    @Test
    @DisplayName("编辑凭证严格校验权限、超管智能体范围、名称、状态与归属")
    void updateKeyRejectsInvalidAndUnauthorizedChanges() {
        var userRepo = mock(UserRepository.class);
        var svc = new OpenApiKeyService(repo, userRepo, mock(AgentRepository.class), mock(AuditRecorder.class), mock(OwnerNameResolver.class));

        var adminUser = new com.shimeta.model.AppUser();
        adminUser.setId("u1");
        adminUser.setRole(UserRole.SUPER_ADMIN.getCode());
        when(userRepo.findById("u1")).thenReturn(Optional.of(adminUser));

        var k = key("k1", null);
        k.setName("联调凭证");
        k.setStatus("ACTIVE");
        k.setScopes(List.of("chat"));
        k.setAgentScope(List.of("a1"));
        when(repo.findById("k1")).thenReturn(Optional.of(k));

        var admin = new CurrentActor("u1", "admin", UserRole.SUPER_ADMIN);
        var emptyAgents = new com.shimeta.model.UpdateOpenApiKeyRequest();
        emptyAgents.setAgentScope(List.of());
        assertThatThrownBy(() -> svc.update("k1", emptyAgents, admin)).isInstanceOf(IllegalArgumentException.class);

        var emptyScopes = new com.shimeta.model.UpdateOpenApiKeyRequest();
        emptyScopes.setScopes(List.of());
        assertThatThrownBy(() -> svc.update("k1", emptyScopes, admin)).isInstanceOf(IllegalArgumentException.class);

        var badScope = new com.shimeta.model.UpdateOpenApiKeyRequest();
        badScope.setScopes(List.of("unknown:scope"));
        assertThatThrownBy(() -> svc.update("k1", badScope, admin)).isInstanceOf(IllegalArgumentException.class);

        var blankName = new com.shimeta.model.UpdateOpenApiKeyRequest();
        blankName.setName("   ");
        assertThatThrownBy(() -> svc.update("k1", blankName, admin)).isInstanceOf(IllegalArgumentException.class);

        var viewer = new CurrentActor("u3", "v", UserRole.VIEWER);
        assertThatThrownBy(() -> svc.update("k1", new com.shimeta.model.UpdateOpenApiKeyRequest(), viewer))
                .isInstanceOf(IllegalStateException.class);

        var other = new CurrentActor("u2", "other", UserRole.DEVELOPER);
        assertThatThrownBy(() -> svc.update("k1", new com.shimeta.model.UpdateOpenApiKeyRequest(), other))
                .isInstanceOf(IllegalStateException.class);

        k.setStatus("REVOKED");
        assertThatThrownBy(() -> svc.update("k1", new com.shimeta.model.UpdateOpenApiKeyRequest(), admin))
                .isInstanceOf(IllegalArgumentException.class);

        k.setStatus("ACTIVE");
        k.setManagedBy(OpenApiKeyService.MANAGED_BY_SHARE_LINK);
        assertThatThrownBy(() -> svc.update("k1", new com.shimeta.model.UpdateOpenApiKeyRequest(), admin))
                .isInstanceOf(IllegalStateException.class);
    }
}
