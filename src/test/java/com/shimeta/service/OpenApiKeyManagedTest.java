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
}
