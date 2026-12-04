package com.shimeta.service;

import com.shimeta.model.ClientCredential;
import com.shimeta.model.UserRole;
import com.shimeta.repository.ClientCredentialRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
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

    private static ClientControlsService.ClientControls controls(Integer rpm, Long tokens, Integer maxInput, String hours,
                                                                 Long total, Long daily) {
        return new ClientControlsService.ClientControls(rpm, tokens, maxInput, hours, total, daily, null, null);
    }

    private static ClientControlsService.ClientControls web(Long total, Long daily) {
        return new ClientControlsService.ClientControls(null, null, null, null, null, null, total, daily);
    }

    @Test
    void savesWebSearchLimitsAndValidatesThem() {
        ClientCredential saved = service.update("cli-1", web(500L, 20L), owner);
        assertThat(saved.getWebSearchLimit()).isEqualTo(500L);
        assertThat(saved.getWebSearchDailyLimit()).isEqualTo(20L);
        assertThat(service.update("cli-1", web(0L, null), owner).getWebSearchLimit()).isNull();
        assertThatThrownBy(() -> service.update("cli-1", web(10L, 20L), owner))
                .hasMessageContaining("联网搜索每日次数上限（20）不能大于总次数上限（10）");
        assertThatThrownBy(() -> service.update("cli-1", web(-1L, null), owner))
                .hasMessageContaining("联网搜索总次数上限不能为负数");
    }

    @Test
    void resetsWebSearchCountersSeparately() {
        client.setWebSearchUsed(9L);
        client.setWebSearchDailyUsed(4L);
        client.setWebSearchDailyDate(LocalDate.now());
        client.setChatCallsUsed(30L);

        service.resetCalls("cli-1", ClientControlsService.ResetScope.WEB_DAILY, owner);
        verify(repo).resetDailyWebSearch("cli-1");
        assertThat(client.getWebSearchToday()).isZero();
        assertThat(client.getWebSearchUsed()).isEqualTo(9L);

        service.resetCalls("cli-1", ClientControlsService.ResetScope.WEB_TOTAL, owner);
        verify(repo).resetWebSearch(eq("cli-1"), any());
        assertThat(client.getWebSearchUsed()).isZero();
        assertThat(client.getChatCallsUsed()).as("不影响对话次数").isEqualTo(30L);
        verify(repo, never()).resetChatCalls(anyString(), any());
    }

    @Test
    void webSearchIsChargedOncePerConversationNoMatterHowManySearches() {
        TerminalControlService runtime = new TerminalControlService(repo);
        LocalDate today = LocalDate.now();
        when(repo.reserveWebSearch("cli-1", today)).thenReturn(1);

        TerminalControlService.TerminalWebSearchQuota quota = runtime.webSearchQuota(client);
        assertThat(quota.acquire().allowed()).isTrue();
        assertThat(quota.acquire().allowed()).isTrue();
        var third = quota.acquire();
        assertThat(third.allowed()).isTrue();
        // 第三次搜索失败：前两次已经成功，这次对话照样算 1 次
        third.refund().run();

        assertThat(quota.charged()).isTrue();
        verify(repo, org.mockito.Mockito.times(1)).reserveWebSearch("cli-1", today);
        verify(repo, never()).releaseWebSearch(anyString(), any());
    }

    @Test
    void webSearchChargeIsRefundedWhenEverySearchInTheConversationFails() {
        TerminalControlService runtime = new TerminalControlService(repo);
        LocalDate today = LocalDate.now();
        when(repo.reserveWebSearch("cli-1", today)).thenReturn(1);

        TerminalControlService.TerminalWebSearchQuota quota = runtime.webSearchQuota(client);
        quota.acquire().refund().run();
        verify(repo).releaseWebSearch("cli-1", today);
        assertThat(quota.charged()).isFalse();

        // 第一次失败退还后又搜索成功：重新扣 1 次
        assertThat(quota.acquire().allowed()).isTrue();
        assertThat(quota.charged()).isTrue();
        verify(repo, org.mockito.Mockito.times(2)).reserveWebSearch("cli-1", today);
    }

    @Test
    void usedUpWebSearchDeniesTheWholeConversationWithoutQueryingAgain() {
        TerminalControlService runtime = new TerminalControlService(repo);
        LocalDate today = LocalDate.now();
        client.setWebSearchDailyLimit(1L);
        when(repo.reserveWebSearch("cli-1", today)).thenReturn(0);

        TerminalControlService.TerminalWebSearchQuota quota = runtime.webSearchQuota(client);
        var denied = quota.acquire();
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.deniedMessage()).startsWith("【联网搜索次数已用完】").contains("今日").contains("每日上限 1 次");
        assertThat(quota.limitedBy()).isEqualTo("daily");
        assertThat(quota.acquire().allowed()).isFalse();
        verify(repo, org.mockito.Mockito.times(1)).reserveWebSearch("cli-1", today);

        assertThat(runtime.webSearchQuota(null)).isNull();
    }

    @Test
    void savesControlsTreatingZeroAndBlankAsUnlimited() {
        ClientCredential saved = service.update("cli-1", controls(60, 0L, 2000, " 08:00-20:00 ", 100L, 10L), owner);
        assertThat(saved.getRateLimitRpm()).isEqualTo(60);
        assertThat(saved.getDailyTokenQuota()).isNull();
        assertThat(saved.getMaxInputChars()).isEqualTo(2000);
        assertThat(saved.getAllowedHours()).isEqualTo("08:00-20:00");
        assertThat(saved.getChatCallLimit()).isEqualTo(100L);
        assertThat(saved.getChatDailyLimit()).isEqualTo(10L);
        verify(audit).record(eq("client.controls"), eq("CLIENT"), eq("cli-1"), eq("SUCCESS"), any(), eq("MEDIUM"), anyString());

        ClientCredential cleared = service.update("cli-1", controls(null, null, null, "", null, 0L), owner);
        assertThat(cleared.getRateLimitRpm()).isNull();
        assertThat(cleared.getAllowedHours()).isNull();
        assertThat(cleared.getChatCallLimit()).isNull();
        assertThat(cleared.getChatDailyLimit()).isNull();
    }

    @Test
    void dailyLimitAloneOrBelowTotalIsAllowedButNotAboveTotal() {
        assertThat(service.update("cli-1", controls(null, null, null, null, null, 50L), owner).getChatDailyLimit()).isEqualTo(50L);
        assertThat(service.update("cli-1", controls(null, null, null, null, 100L, 100L), owner).getChatDailyLimit()).isEqualTo(100L);
        assertThatThrownBy(() -> service.update("cli-1", controls(null, null, null, null, 100L, 200L), owner))
                .hasMessageContaining("每日对话次数上限（200）不能大于总对话次数上限（100）");
    }

    @Test
    void onlyActiveTerminalsCanBeControlled() {
        client.setStatus("PENDING");
        assertThatThrownBy(() -> service.update("cli-1", controls(60, null, null, null, 10L, null), owner))
                .hasMessageContaining("只有已启用的终端");
        client.setStatus("DISABLED");
        assertThatThrownBy(() -> service.update("cli-1", controls(60, null, null, null, 10L, null), owner))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validatesValuesAndPermissions() {
        assertThatThrownBy(() -> service.update("cli-1", controls(null, null, null, "8点到20点", null, null), owner))
                .hasMessageContaining("HH:mm-HH:mm");
        assertThatThrownBy(() -> service.update("cli-1", controls(null, null, null, null, -5L, null), owner))
                .hasMessageContaining("负数");
        assertThatThrownBy(() -> service.update("cli-1", controls(null, null, null, null, null, -1L), owner))
                .hasMessageContaining("每日对话次数上限不能为负数");
        assertThatThrownBy(() -> service.update("cli-1", controls(200_000, null, null, null, null, null), owner))
                .hasMessageContaining("不能超过");
        CurrentActor other = new CurrentActor("u2", "other", UserRole.DEVELOPER);
        assertThatThrownBy(() -> service.update("cli-1", controls(60, null, null, null, null, null), other))
                .isInstanceOf(IllegalStateException.class);
        CurrentActor viewer = new CurrentActor("v1", "viewer", UserRole.VIEWER);
        assertThatThrownBy(() -> service.resetCalls("cli-1", ClientControlsService.ResetScope.TOTAL, viewer))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void resetTotalAndDailyAreIndependent() {
        client.setChatCallsUsed(37L);
        client.setChatDailyUsed(5L);
        client.setChatDailyDate(LocalDate.now());

        ClientCredential afterDaily = service.resetCalls("cli-1", ClientControlsService.ResetScope.DAILY, owner);
        verify(repo).resetDailyChatCalls("cli-1");
        verify(repo, never()).resetChatCalls(anyString(), any());
        assertThat(afterDaily.getChatCallsToday()).isZero();
        assertThat(afterDaily.getChatCallsUsed()).isEqualTo(37L);
        verify(audit).record(eq("client.calls_reset"), eq("CLIENT"), eq("cli-1"), eq("SUCCESS"), any(), eq("MEDIUM"), eq("SN-001 today=5 -> 0"));

        ClientCredential afterTotal = service.resetCalls("cli-1", ClientControlsService.ResetScope.TOTAL, owner);
        verify(repo).resetChatCalls(eq("cli-1"), any());
        assertThat(afterTotal.getChatCallsUsed()).isZero();
        assertThat(afterTotal.getChatCallsResetAt()).isNotNull();
        verify(audit).record(eq("client.calls_reset"), eq("CLIENT"), eq("cli-1"), eq("SUCCESS"), any(), eq("MEDIUM"), eq("SN-001 used=37 -> 0"));
    }

    @Test
    void todayCountIsZeroWhenCounterIsFromAnotherDay() {
        client.setChatDailyUsed(8L);
        client.setChatDailyDate(LocalDate.now().minusDays(1));
        assertThat(client.getChatCallsToday()).isZero();
        client.setChatDailyDate(LocalDate.now());
        assertThat(client.getChatCallsToday()).isEqualTo(8L);
    }

    @Test
    void reservationReportsWhichLimitWasHit() {
        TerminalControlService runtime = new TerminalControlService(repo);
        LocalDate today = LocalDate.now();
        when(repo.reserveChatCall("cli-1", today)).thenReturn(1, 0, 0);

        TerminalControlService.CallReservation ok = runtime.reserveChatCall(client);
        assertThat(ok.allowed()).isTrue();
        assertThat(ok.day()).isEqualTo(today);

        // 总次数还有余量，被拒说明是每日次数用完
        client.setChatCallLimit(100L);
        client.setChatCallsUsed(20L);
        client.setChatDailyLimit(10L);
        TerminalControlService.CallReservation daily = runtime.reserveChatCall(client);
        assertThat(daily.allowed()).isFalse();
        assertThat(daily.hit()).isEqualTo(TerminalControlService.LimitHit.DAILY);
        assertThat(TerminalControlService.limitExceededMessage(daily)).contains("今日对话次数已用完").contains("10");

        // 两个都用完时报总次数：它需要管理员处理，第二天也不会恢复
        client.setChatCallsUsed(100L);
        TerminalControlService.CallReservation total = runtime.reserveChatCall(client);
        assertThat(total.hit()).isEqualTo(TerminalControlService.LimitHit.TOTAL);
        assertThat(TerminalControlService.limitExceededMessage(total)).contains("总次数已用完").contains("100");

        assertThat(runtime.reserveChatCall(null).allowed()).isTrue();
    }

    @Test
    void releaseRefundsTheDayThatWasCounted() {
        TerminalControlService runtime = new TerminalControlService(repo);
        LocalDate yesterday = LocalDate.now().minusDays(1);
        runtime.releaseChatCall(new TerminalControlService.CallReservation(true, null, yesterday, client));
        verify(repo).releaseChatCall("cli-1", yesterday);

        runtime.releaseChatCall(new TerminalControlService.CallReservation(false, TerminalControlService.LimitHit.DAILY, yesterday, client));
        runtime.releaseChatCall(null);
        verify(repo).releaseChatCall(anyString(), any());
    }

    @Test
    void retryAfterPointsToMidnight() {
        assertThat(TerminalControlService.secondsUntilTomorrow(LocalDateTime.of(2026, 1, 1, 23, 59, 0))).isEqualTo(60);
        assertThat(TerminalControlService.secondsUntilTomorrow(LocalDateTime.of(2026, 1, 1, 0, 0, 0))).isEqualTo(86_400);
    }

    @Test
    void terminalRuntimeChecks() {
        TerminalControlService runtime = new TerminalControlService(repo);
        client.setMaxInputChars(5);
        assertThat(runtime.checkInput(client, "12345")).isNull();
        assertThat(runtime.checkInput(client, "123456")).contains("超过该接入终端的最大限制 5");
        assertThat(runtime.checkInput(null, "x".repeat(100))).isNull();

        assertThat(GuardrailPolicyService.isWithinHours("08:00-20:00", LocalTime.of(12, 0))).isTrue();
        assertThat(GuardrailPolicyService.isWithinHours("08:00-20:00", LocalTime.of(21, 0))).isFalse();
        assertThat(GuardrailPolicyService.isWithinHours("22:00-06:00", LocalTime.of(23, 30))).isTrue();
        assertThat(GuardrailPolicyService.isWithinHours(null, LocalTime.of(3, 0))).isTrue();
        assertThat(GuardrailPolicyService.isValidHours("25:00-06:00")).isFalse();
    }
}
