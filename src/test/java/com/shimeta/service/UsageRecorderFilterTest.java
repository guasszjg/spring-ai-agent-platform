package com.shimeta.service;

import com.shimeta.model.ClientCredential;
import com.shimeta.model.UsageDaily;
import com.shimeta.repository.ClientCredentialRepository;
import com.shimeta.repository.OpenApiCallLogRepository;
import com.shimeta.repository.UsageDailyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UsageRecorderFilterTest {

    private UsageDailyRepository usageDailyRepository;
    private ClientCredentialRepository clientCredentialRepository;
    private UsageRecorder usageRecorder;

    @BeforeEach
    void setUp() {
        OpenApiCallLogRepository callLogRepository = mock(OpenApiCallLogRepository.class);
        usageDailyRepository = mock(UsageDailyRepository.class);
        clientCredentialRepository = mock(ClientCredentialRepository.class);
        usageRecorder = new UsageRecorder(callLogRepository, usageDailyRepository);
        usageRecorder.setClientCredentialRepository(clientCredentialRepository);
    }

    @Test
    void filtersDailyAndSummaryByAgentAndClientTypeAndMacWithoutSeparators() {
        LocalDate from = LocalDate.of(2026, 11, 1);
        LocalDate to = LocalDate.of(2026, 11, 30);

        ClientCredential snClient = new ClientCredential();
        snClient.setId("cli-sn-1");
        snClient.setClientType("SN");
        snClient.setClientId("RK3588-001");
        snClient.setLabel("深圳门店-1号机");

        ClientCredential macClient = new ClientCredential();
        macClient.setId("cli-mac-1");
        macClient.setClientType("MAC");
        macClient.setClientId("AA:BB:CC:DD:EE:FF");
        macClient.setLabel("大厅广告机");

        when(clientCredentialRepository.findAllByOrderByUpdatedAtDesc())
                .thenReturn(List.of(snClient, macClient));

        UsageDaily d1 = new UsageDaily();
        d1.setId("d1");
        d1.setStatDate(LocalDate.of(2026, 11, 20));
        d1.setAgentId("agent-f699f346");
        d1.setClientCredentialId("cli-sn-1");
        d1.setCalls(10);
        d1.setPromptTokens(1000);
        d1.setCompletionTokens(200);

        UsageDaily d2 = new UsageDaily();
        d2.setId("d2");
        d2.setStatDate(LocalDate.of(2026, 11, 21));
        d2.setAgentId("agent-f1a9f7cb");
        d2.setClientCredentialId("cli-mac-1");
        d2.setCalls(5);
        d2.setPromptTokens(500);
        d2.setCompletionTokens(100);

        when(usageDailyRepository.findByStatDateBetweenOrderByStatDateDesc(from, to))
                .thenReturn(List.of(d2, d1));

        // 1. 按智能体 ID 筛选
        List<UsageDaily> byAgent = usageRecorder.getDailyList(null, from, to, "f699", null, null);
        assertEquals(1, byAgent.size());
        assertEquals("d1", byAgent.get(0).getId());

        // 2. 按 MAC 类型 + 不带冒号的 MAC 关键词筛选
        List<UsageDaily> byMac = usageRecorder.getDailyList(null, from, to, null, "MAC", "aabbccdd");
        assertEquals(1, byMac.size());
        assertEquals("d2", byMac.get(0).getId());

        // 3. 汇总口径与筛选结果一致
        Map<String, Object> summary = usageRecorder.getSummary(null, from, to, null, "SN", "RK3588");
        assertEquals(10L, summary.get("calls"));
        assertEquals(1000L, summary.get("promptTokens"));
        assertEquals(200L, summary.get("completionTokens"));

        // 4. 不存在的类型/关键词返回空与 0
        Map<String, Object> emptySummary = usageRecorder.getSummary(null, from, to, null, "IMEI", null);
        assertEquals(0L, emptySummary.get("calls"));
    }
}
