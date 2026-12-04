package com.shimeta.service;

import com.shimeta.model.ClientCredential;
import com.shimeta.model.UserRole;
import com.shimeta.repository.AuditEventRepository;
import com.shimeta.repository.ClientCredentialRepository;
import com.shimeta.repository.ExternalIdentityRepository;
import com.shimeta.repository.GuardrailPolicyRepository;
import com.shimeta.repository.OpenApiKeyRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SecurityPlatformServiceP2Test {

    @Mock
    private OpenApiKeyRepository keyRepository;
    @Mock
    private ClientCredentialRepository clientRepository;
    @Mock
    private GuardrailPolicyRepository policyRepository;
    @Mock
    private AuditEventRepository auditEventRepository;
    @Mock
    private ExternalIdentityRepository identityRepository;
    @Mock
    private AuditRecorder auditRecorder;
    @Mock
    private OwnerNameResolver ownerNameResolver;
    @Mock
    private GuardrailPolicyService guardrailPolicyService;

    private SecurityPlatformService service;

    @BeforeEach
    void setUp() {
        service = new SecurityPlatformService(
                keyRepository,
                clientRepository,
                policyRepository,
                auditEventRepository,
                identityRepository,
                auditRecorder,
                ownerNameResolver,
                guardrailPolicyService
        );
    }

    @Test
    void batchApprove_shouldApprovePendingClients() {
        CurrentActor actor = new CurrentActor("dev-1", "dev_user", UserRole.DEVELOPER);

        ClientCredential c1 = new ClientCredential();
        c1.setId("cli-1");
        c1.setOwnerId("dev-1");
        c1.setStatus("PENDING");
        c1.setClientId("DEV-001");

        when(clientRepository.findById("cli-1")).thenReturn(Optional.of(c1));

        Map<String, Object> res = service.batchApprove(List.of("cli-1"), actor);

        assertEquals(1, res.get("approvedCount"));
        assertEquals("ACTIVE", c1.getStatus());
        verify(clientRepository).save(c1);
    }

    @Test
    void exportClientsCsv_shouldIncludeUtf8BomAndHeaders() {
        CurrentActor actor = new CurrentActor("dev-1", "dev_user", UserRole.DEVELOPER);

        ClientCredential c = new ClientCredential();
        c.setId("cli-1");
        c.setOwnerId("dev-1");
        c.setClientType("SN");
        c.setClientId("SN12345");
        c.setLabel("Test Device");
        c.setStatus("ACTIVE");
        c.setRateLimitRpm(100);
        c.setDailyTokenQuota(50000L);

        when(clientRepository.findByOwnerIdOrderByUpdatedAtDesc("dev-1")).thenReturn(List.of(c));

        String csv = service.exportClientsCsv(actor);

        assertNotNull(csv);
        assertTrue(csv.startsWith("\uFEFF"));
        assertTrue(csv.contains("终端类型,终端标识,标签名称"));
        assertTrue(csv.contains("SN,SN12345,Test Device"));
        assertTrue(csv.contains("100,50000"));
    }

    @Test
    void importClientsCsv_shouldImportStandardCsv() {
        CurrentActor actor = new CurrentActor("dev-1", "dev_user", UserRole.DEVELOPER);

        when(clientRepository.save(any(ClientCredential.class))).thenAnswer(invocation -> invocation.getArgument(0));

        String csv = "终端类型,终端标识,标签名称,授权智能体,限流RPM,每日Token配额\n" +
                "SN,SN-A001,车间机1,,120,50000\n" +
                "MAC,00:11:22:33:44:55,门禁机,,60,20000\n";

        Map<String, Object> result = service.importClientsCsv(csv, actor);

        assertEquals(2, result.get("total"));
        assertEquals(2, result.get("imported"));
        assertEquals(0, result.get("failed"));
        verify(clientRepository, times(2)).save(any(ClientCredential.class));
    }

    @Test
    void exportClientsCsv_shouldIncludeDeviceControlColumns() {
        CurrentActor actor = new CurrentActor("dev-1", "dev_user", UserRole.DEVELOPER);
        ClientCredential c = new ClientCredential();
        c.setId("cli-1");
        c.setOwnerId("dev-1");
        c.setClientType("SN");
        c.setClientId("SN12345");
        c.setStatus("ACTIVE");
        c.setMaxInputChars(2000);
        c.setAllowedHours("08:00-22:00");
        c.setChatCallLimit(100L);
        c.setChatCallsUsed(37L);
        c.setChatDailyLimit(20L);
        c.setChatDailyUsed(3L);
        c.setChatDailyDate(java.time.LocalDate.now());
        when(clientRepository.findByOwnerIdOrderByUpdatedAtDesc("dev-1")).thenReturn(List.of(c));

        String csv = service.exportClientsCsv(actor);

        assertTrue(csv.contains("最近活跃时间,最大输入字符,允许调用时段,总对话次数上限,已用对话次数,每日对话次数上限,今日已用次数"));
        assertTrue(csv.contains(",2000,08:00-22:00,100,37,20,3"));
    }

    @Test
    void importClientsCsv_shouldApplyDeviceControlColumns() {
        CurrentActor actor = new CurrentActor("dev-1", "dev_user", UserRole.DEVELOPER);
        List<ClientCredential> saved = new java.util.ArrayList<>();
        when(clientRepository.save(any(ClientCredential.class))).thenAnswer(inv -> {
            saved.add(inv.getArgument(0));
            return inv.getArgument(0);
        });

        String csv = "终端类型,终端标识,标签名称,授权智能体,限流RPM,每日Token配额,最大输入字符,允许调用时段,对话次数上限\n" +
                "SN,SN-A001,门店机1,,120,50000,2000,08:00-22:00,100,10\n" +
                "SN,SN-A002,门店机2,,,,,,\n";

        Map<String, Object> result = service.importClientsCsv(csv, actor);

        assertEquals(2, result.get("imported"));
        ClientCredential first = saved.stream().filter(c -> "SN-A001".equals(c.getClientId())).reduce((a, b) -> b).orElseThrow();
        assertEquals(2000, first.getMaxInputChars());
        assertEquals("08:00-22:00", first.getAllowedHours());
        assertEquals(100L, first.getChatCallLimit());
        assertEquals(10L, first.getChatDailyLimit());
        ClientCredential second = saved.stream().filter(c -> "SN-A002".equals(c.getClientId())).reduce((a, b) -> b).orElseThrow();
        assertNull(second.getChatCallLimit());
        assertNull(second.getAllowedHours());
    }

    @Test
    void importClientsCsv_shouldReadControlsFromExportedFormat() {
        CurrentActor actor = new CurrentActor("dev-1", "dev_user", UserRole.DEVELOPER);
        List<ClientCredential> saved = new java.util.ArrayList<>();
        when(clientRepository.save(any(ClientCredential.class))).thenAnswer(inv -> {
            saved.add(inv.getArgument(0));
            return inv.getArgument(0);
        });

        String csv = "ID,终端类型,终端标识,标签名称,所属开发者,状态,限流RPM,每日Token配额,授权智能体,最近活跃时间,最大输入字符,允许调用时段,对话次数上限,已用对话次数\n" +
                "cli-old,SN,SN-B001,旧机,dev_user,ACTIVE,60,,,,500,22:00-06:00,30,12,5,2\n";

        Map<String, Object> result = service.importClientsCsv(csv, actor);

        assertEquals(1, result.get("imported"));
        ClientCredential last = saved.get(saved.size() - 1);
        assertEquals(60, last.getRateLimitRpm());
        assertEquals(500, last.getMaxInputChars());
        assertEquals("22:00-06:00", last.getAllowedHours());
        assertEquals(30L, last.getChatCallLimit());
        assertEquals(5L, last.getChatDailyLimit());
        assertEquals(0L, last.getChatCallsToday(), "今日已用次数只导出不导入");
        assertEquals(0L, last.getChatCallsUsed(), "已用次数只导出不导入");
    }

    @Test
    void importClientsCsv_shouldFailRowsWithInvalidControls() {
        CurrentActor actor = new CurrentActor("dev-1", "dev_user", UserRole.DEVELOPER);
        lenient().when(clientRepository.save(any(ClientCredential.class))).thenAnswer(inv -> inv.getArgument(0));

        String csv = "终端类型,终端标识,标签名称,授权智能体,限流RPM,每日Token配额,最大输入字符,允许调用时段,对话次数上限\n" +
                "SN,SN-C001,,,,,,8点到20点,\n" +
                "SN,SN-C002,,,,,,,一百\n" +
                "SN,SN-C003,,,,,,,-5\n" +
                "SN,SN-C004,,,,,,,100\n" +
                "SN,SN-C005,,,,,,,100,200\n";

        Map<String, Object> result = service.importClientsCsv(csv, actor);

        assertEquals(1, result.get("imported"));
        assertEquals(4, result.get("failed"));
        @SuppressWarnings("unchecked")
        List<String> errors = (List<String>) result.get("errors");
        assertTrue(errors.get(0).startsWith("SN-C001: 允许调用时段格式"));
        assertTrue(errors.get(1).contains("对话次数上限应为整数"));
        assertTrue(errors.get(2).contains("不能为负数"));
        assertTrue(errors.get(3).contains("不能大于总对话次数上限"));
    }

    @Test
    void csvCarriesWebSearchLimits() {
        CurrentActor actor = new CurrentActor("dev-1", "dev_user", UserRole.DEVELOPER);
        ClientCredential c = new ClientCredential();
        c.setId("cli-1");
        c.setOwnerId("dev-1");
        c.setClientType("SN");
        c.setClientId("SN12345");
        c.setStatus("ACTIVE");
        c.setWebSearchLimit(500L);
        c.setWebSearchUsed(12L);
        c.setWebSearchDailyLimit(20L);
        c.setWebSearchDailyUsed(4L);
        c.setWebSearchDailyDate(java.time.LocalDate.now());
        when(clientRepository.findByOwnerIdOrderByUpdatedAtDesc("dev-1")).thenReturn(List.of(c));
        String csv = service.exportClientsCsv(actor);
        assertTrue(csv.contains("今日已用次数,联网总次数上限,联网已用次数,联网每日次数上限,联网今日已用次数"));
        assertTrue(csv.contains(",500,12,20,4"));

        List<ClientCredential> saved = new java.util.ArrayList<>();
        when(clientRepository.save(any(ClientCredential.class))).thenAnswer(inv -> {
            saved.add(inv.getArgument(0));
            return inv.getArgument(0);
        });
        String standard = "终端类型,终端标识,标签名称,授权智能体,限流RPM,每日Token配额,最大输入字符,允许调用时段,总对话次数上限,每日对话次数上限,联网总次数上限,联网每日次数上限\n" +
                "SN,SN-W001,,,,,,,,,300,10\n" +
                "SN,SN-W002,,,,,,,,,5,10\n";
        Map<String, Object> result = service.importClientsCsv(standard, actor);
        assertEquals(1, result.get("imported"));
        ClientCredential w = saved.stream().filter(x -> "SN-W001".equals(x.getClientId())).reduce((a, b) -> b).orElseThrow();
        assertEquals(300L, w.getWebSearchLimit());
        assertEquals(10L, w.getWebSearchDailyLimit());

        saved.clear();
        String exported = "ID,终端类型,终端标识,标签名称,所属开发者,状态,限流RPM,每日Token配额,授权智能体,最近活跃时间,最大输入字符,允许调用时段,总对话次数上限,已用对话次数,每日对话次数上限,今日已用次数,联网总次数上限,联网已用次数,联网每日次数上限,联网今日已用次数\n" +
                "cli-x,SN,SN-W003,,dev_user,ACTIVE,,,,,,,,0,,0,80,7,8,3\n";
        assertEquals(1, service.importClientsCsv(exported, actor).get("imported"));
        ClientCredential e = saved.get(saved.size() - 1);
        assertEquals(80L, e.getWebSearchLimit());
        assertEquals(8L, e.getWebSearchDailyLimit());
        assertEquals(0L, e.getWebSearchUsed(), "已用次数只导出不导入");
    }
}
