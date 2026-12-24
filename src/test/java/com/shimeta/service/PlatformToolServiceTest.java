package com.shimeta.service;

import com.shimeta.config.SecretCrypto;
import com.shimeta.config.OutboundUrlValidator;
import com.shimeta.model.PageResult;
import com.shimeta.model.PlatformTool;
import com.shimeta.model.PlatformToolUpdateRequest;
import com.shimeta.model.PlatformToolView;
import com.shimeta.repository.PlatformToolRepository;
import com.shimeta.tool.AgentToolRegistry;
import com.shimeta.tool.PlatformToolCatalog;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PlatformToolServiceTest {

    @Test
    void explicitSearchCredentialNeverFallsBackOrChangesTheSavedKey() {
        PlatformToolRepository repo = mock(PlatformToolRepository.class);
        SecretCrypto crypto = new SecretCrypto("test-only-master-secret");
        AgentToolRegistry registry = mock(AgentToolRegistry.class);
        LlmGatewayService gateway = mock(LlmGatewayService.class);
        PlatformToolService service = new PlatformToolService(repo, crypto, new ObjectMapper(), registry, mock(OutboundUrlValidator.class));
        service.setGatewayService(gateway);
        PlatformTool tool = new PlatformTool();
        tool.setId(PlatformToolService.DEEPSEEK_SEARCH_TOOL_ID);
        tool.setCode(PlatformToolService.DEEPSEEK_SEARCH_TOOL_CODE);
        tool.setApiKeyEncrypted(crypto.encrypt("saved"));
        when(repo.findById(tool.getId())).thenReturn(Optional.of(tool));
        when(gateway.deepSeekApiKey()).thenReturn("gateway");
        when(registry.testDeepSeekSearch(any())).thenAnswer(call -> Map.of("used", call.getArgument(0, String.class)));
        assertThat(service.get(tool.getId()).isHasFallbackKey()).isTrue();
        assertThat(service.testConnection(tool.getId(), "draft", "GATEWAY")).containsEntry("used", "gateway");
        assertThat(service.testConnection(tool.getId(), "draft", "SAVED")).containsEntry("used", "saved");
        assertThat(service.testConnection(tool.getId(), " draft ", "DRAFT")).containsEntry("used", "draft");
        assertThat(service.testConnection(tool.getId(), null)).containsEntry("used", "saved");
        for (String source : List.of("DRAFT", "SYSTEM", "NONE", "unknown")) {
            assertThatThrownBy(() -> service.testConnection(tool.getId(), " ", source))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        when(gateway.deepSeekApiKey()).thenReturn(null);
        assertThatThrownBy(() -> service.testConnection(tool.getId(), "draft", "GATEWAY"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(crypto.decrypt(tool.getApiKeyEncrypted())).isEqualTo("saved");
        tool.setApiKeyEncrypted(null);
        when(gateway.deepSeekApiKey()).thenReturn("gateway");
        assertThatThrownBy(() -> service.testConnection(tool.getId(), null, "SAVED"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.testConnection(tool.getId(), null)).containsEntry("used", "gateway");
    }

    @Test
    void restrictsSystemAndGatewayCredentialsToTheirOwnTools() {
        PlatformToolRepository repo = mock(PlatformToolRepository.class);
        SecretCrypto crypto = new SecretCrypto("test-only-master-secret");
        AgentToolRegistry registry = mock(AgentToolRegistry.class);
        PlatformToolService service = new PlatformToolService(repo, crypto, new ObjectMapper(), registry, mock(OutboundUrlValidator.class));
        PlatformTool tool = new PlatformTool();
        tool.setId("custom");
        tool.setCode("custom");
        tool.setCategory("CUSTOM");
        tool.setApiKeyEncrypted(crypto.encrypt("saved"));
        when(repo.findById("custom")).thenReturn(Optional.of(tool));
        for (String source : List.of("GATEWAY", "SYSTEM")) {
            assertThatThrownBy(() -> service.testConnection("custom", null, source))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        service.testConnection("custom", "ignored", "NONE");
        org.mockito.Mockito.verify(registry).testHttpTool(org.mockito.ArgumentMatchers.argThat(spec -> spec.getApiKey() == null));
        tool.setCode(PlatformToolService.BOCHA_TOOL_CODE);
        service.testConnection("custom", "ignored", "SYSTEM");
        org.mockito.Mockito.verify(registry).testSystemBochaConnection();
    }

    @Test
    void updateEncryptsBochaKeyAndExposesMaskedView() {
        PlatformToolRepository repository = mock(PlatformToolRepository.class);
        SecretCrypto crypto = new SecretCrypto("test-only-master-secret");
        AgentToolRegistry registry = mock(AgentToolRegistry.class);
        PlatformToolService service = new PlatformToolService(repository, crypto, new ObjectMapper(), registry, mock(com.shimeta.config.OutboundUrlValidator.class));

        PlatformTool entity = new PlatformTool();
        entity.setId(PlatformToolService.BOCHA_TOOL_ID);
        entity.setCode(PlatformToolService.BOCHA_TOOL_CODE);
        entity.setName("联网检索");
        entity.setTitle("Bocha Web Search");
        entity.setPrefix("bocha");
        entity.setCustomIcon("bocha");
        entity.setEnabled(true);
        when(repository.findById(PlatformToolService.BOCHA_TOOL_ID)).thenReturn(Optional.of(entity));
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        PlatformToolUpdateRequest req = new PlatformToolUpdateRequest();
        req.setApiKey("sk-platform-bocha-key");
        req.setConfig(Map.of("count", 8, "freshness", "oneDay", "summary", true));

        PlatformToolView view = service.update(PlatformToolService.BOCHA_TOOL_ID, req);
        assertThat(entity.getApiKeyEncrypted()).startsWith("enc:v1:");
        assertThat(entity.getApiKeyEncrypted()).doesNotContain("sk-platform-bocha-key");
        assertThat(view.isHasApiKey()).isTrue();
        assertThat(view.getApiKeyMasked()).contains("...");
        assertThat(view.getConfig().get("count")).isEqualTo(8);
        assertThat(service.getBochaApiKey()).isEqualTo("sk-platform-bocha-key");
    }

    @Test
    void listSeedsSevenBuiltinToolsWhenTableEmpty() {
        PlatformToolRepository repository = mock(PlatformToolRepository.class);
        SecretCrypto crypto = new SecretCrypto("test-only-master-secret");
        AgentToolRegistry registry = mock(AgentToolRegistry.class);
        PlatformToolService service = new PlatformToolService(repository, crypto, new ObjectMapper(), registry, mock(com.shimeta.config.OutboundUrlValidator.class));

        when(repository.existsById(any())).thenReturn(false);
        when(repository.findByCode(any())).thenReturn(Optional.empty());
        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        when(repository.findAllByOrderBySortOrderAsc()).thenReturn(PlatformToolCatalog.builtins());

        assertThat(service.list()).hasSize(8);
        assertThat(service.list())
                .extracting(PlatformToolView::getName)
                .contains("时区转换", "时间戳转换", "获取当前时间", "获取时间戳", "星期几计算器", "联网检索");
    }

    @Test
    void createCustomHttpToolThenPageAndRejectBuiltinDelete() {
        PlatformToolRepository repository = mock(PlatformToolRepository.class);
        SecretCrypto crypto = new SecretCrypto("test-only-master-secret");
        AgentToolRegistry registry = mock(AgentToolRegistry.class);
        OutboundUrlValidator urlValidator = mock(OutboundUrlValidator.class);
        doNothing().when(urlValidator).validateProviderBaseUrl(any());
        PlatformToolService service = new PlatformToolService(repository, crypto, new ObjectMapper(), registry, urlValidator);

        when(repository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        PlatformToolUpdateRequest req = new PlatformToolUpdateRequest();
        req.setName("订单查询");
        req.setDescription("当用户询问订单状态时调用");
        req.setConfig(Map.of("url", "https://api.example.com/orders", "method", "POST"));

        PlatformToolView created = service.create(req);
        assertThat(created.getBuiltin()).isFalse();
        assertThat(created.getCategory()).isEqualTo("CUSTOM");
        assertThat(created.getCode()).startsWith("http_");
        assertThat(created.getConfig().get("url")).isEqualTo("https://api.example.com/orders");

        List<PlatformTool> stored = new ArrayList<>(PlatformToolCatalog.builtins());
        PlatformTool custom = new PlatformTool();
        custom.setId(created.getId());
        custom.setCode(created.getCode());
        custom.setName(created.getName());
        custom.setTitle(created.getTitle());
        custom.setPrefix("http");
        custom.setCategory("CUSTOM");
        custom.setEnabled(true);
        custom.setBuiltin(false);
        custom.setConfigJson("{\"url\":\"https://api.example.com/orders\",\"method\":\"POST\"}");
        stored.add(custom);
        when(repository.existsById(any())).thenReturn(true);
        when(repository.findAllByOrderBySortOrderAsc()).thenReturn(stored);

        PageResult<PlatformToolView> first = service.page(null, null, 1, 6);
        assertThat(first.getTotal()).isEqualTo(stored.size());
        assertThat(first.getRecords()).hasSize(6);
        PageResult<PlatformToolView> second = service.page(null, "CUSTOM", 1, 6);
        assertThat(second.getTotal()).isEqualTo(1);
        assertThat(second.getRecords().get(0).getName()).isEqualTo("订单查询");

        PlatformTool builtin = PlatformToolCatalog.builtins().get(0);
        when(repository.findById(builtin.getId())).thenReturn(Optional.of(builtin));
        assertThatThrownBy(() -> service.delete(builtin.getId()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("内置工具不能删除");
    }
}
