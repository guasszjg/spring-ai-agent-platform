package com.shimeta.service;

import com.shimeta.model.ClientCredential;
import com.shimeta.model.UserRole;
import com.shimeta.repository.ClientCredentialRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClientControlsServiceTest {

    private final ClientCredentialRepository repo = mock(ClientCredentialRepository.class);
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private final ClientControlsService service = new ClientControlsService(repo, audit);
    private final CurrentActor owner = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
    private ClientCredential client;

    @BeforeEach
    void setUp() {
        client = new ClientCredential();
        client.setId("cli-1");
        client.setOwnerId("u1");
        client.setClientId("SN-001");
        client.setStatus("ACTIVE");
        when(repo.findById("cli-1")).thenReturn(Optional.of(client));
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    void savesControlsTreatingZeroAndBlankAsUnlimited() {
        ClientCredential saved = service.update("cli-1",
                new ClientControlsService.ClientControls(60, 0L, 2000, " 08:00-20:00 ", 100L), owner);
        assertThat(saved.getRateLimitRpm()).isEqualTo(60);
        assertThat(saved.getDailyTokenQuota()).isNull();
        assertThat(saved.getMaxInputChars()).isEqualTo(2000);
        assertThat(saved.getAllowedHours()).isEqualTo("08:00-20:00");
        assertThat(saved.getChatCallLimit()).isEqualTo(100L);
        verify(audit).record(eq("client.controls"), eq("CLIENT"), eq("cli-1"), eq("SUCCESS"), any(), eq("MEDIUM"), anyString());

        ClientCredential cleared = service.update("cli-1", new ClientControlsService.ClientControls(null, null, null, "", null), owner);
        assertThat(cleared.getRateLimitRpm()).isNull();
        assertThat(cleared.getAllowedHours()).isNull();
        assertThat(cleared.getChatCallLimit()).isNull();
    }

    @Test
    void onlyActiveTerminalsCanBeControlled() {
        client.setStatus("PENDING");
        assertThatThrownBy(() -> service.update("cli-1", new ClientControlsService.ClientControls(60, null, null, null, 10L), owner))
                .hasMessageContaining("只有已启用的终端");
        client.setStatus("DISABLED");
        assertThatThrownBy(() -> service.update("cli-1", new ClientControlsService.ClientControls(60, null, null, null, 10L), owner))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validatesValuesAndPermissions() {
        assertThatThrownBy(() -> service.update("cli-1", new ClientControlsService.ClientControls(null, null, null, "8点到20点", null), owner))
                .hasMessageContaining("HH:mm-HH:mm");
        assertThatThrownBy(() -> service.update("cli-1", new ClientControlsService.ClientControls(null, null, null, null, -5L), owner))
                .hasMessageContaining("负数");
        assertThatThrownBy(() -> service.update("cli-1", new ClientControlsService.ClientControls(200_000, null, null, null, null), owner))
                .hasMessageContaining("不能超过");
        CurrentActor other = new CurrentActor("u2", "other", UserRole.DEVELOPER);
        assertThatThrownBy(() -> service.update("cli-1", new ClientControlsService.ClientControls(60, null, null, null, null), other))
                .isInstanceOf(IllegalStateException.class);
        CurrentActor viewer = new CurrentActor("v1", "viewer", UserRole.VIEWER);
        assertThatThrownBy(() -> service.resetCalls("cli-1", viewer)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void resetClearsUsedCallsAndAudits() {
        client.setChatCallsUsed(37L);
        ClientCredential after = service.resetCalls("cli-1", owner);
        verify(repo).resetChatCalls(eq("cli-1"), any());
        assertThat(after.getChatCallsUsed()).isZero();
        verify(audit).record(eq("client.calls_reset"), eq("CLIENT"), eq("cli-1"), eq("SUCCESS"), any(), eq("MEDIUM"), eq("SN-001 used=37 -> 0"));
    }

    @Test
    void terminalRuntimeChecks() {
        TerminalControlService runtime = new TerminalControlService(repo);
        client.setMaxInputChars(5);
        assertThat(runtime.checkInput(client, "12345")).isNull();
        assertThat(runtime.checkInput(client, "123456")).contains("超过该接入终端的最大限制 5");
        assertThat(runtime.checkInput(null, "x".repeat(100))).isNull();

        when(repo.reserveChatCall("cli-1")).thenReturn(1, 0);
        assertThat(runtime.reserveChatCall(client)).isTrue();
        assertThat(runtime.reserveChatCall(client)).isFalse();
        assertThat(runtime.reserveChatCall(null)).isTrue();

        assertThat(GuardrailPolicyService.isWithinHours("08:00-20:00", LocalTime.of(12, 0))).isTrue();
        assertThat(GuardrailPolicyService.isWithinHours("08:00-20:00", LocalTime.of(21, 0))).isFalse();
        assertThat(GuardrailPolicyService.isWithinHours("22:00-06:00", LocalTime.of(23, 30))).isTrue();
        assertThat(GuardrailPolicyService.isWithinHours(null, LocalTime.of(3, 0))).isTrue();
        assertThat(GuardrailPolicyService.isValidHours("25:00-06:00")).isFalse();
    }
}
