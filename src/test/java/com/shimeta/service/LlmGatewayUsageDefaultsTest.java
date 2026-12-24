package com.shimeta.service;

import com.shimeta.config.OutboundUrlValidator;
import com.shimeta.config.SecretCrypto;
import com.shimeta.model.GatewayPolicy;
import com.shimeta.model.LlmProtocolType;
import com.shimeta.model.LlmProvider;
import com.shimeta.model.ModelUsageDefault;
import com.shimeta.repository.GatewayPolicyRepository;
import com.shimeta.repository.LlmProviderRepository;
import com.shimeta.repository.ModelUsageDefaultRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** v2.1.0 U：按用途设置默认模型（AI 助手、后台生成、图片识别），旧字段迁移与兼容 */
class LlmGatewayUsageDefaultsTest {

    private final LlmProviderRepository providerRepository = mock(LlmProviderRepository.class);
    private final GatewayPolicyRepository policyRepository = mock(GatewayPolicyRepository.class);
    private final ModelUsageDefaultRepository usageRepository = mock(ModelUsageDefaultRepository.class);
    private final OpenAiCompatibleClient openAi = mock(OpenAiCompatibleClient.class);
    private final List<LlmProvider> providers = new ArrayList<>();
    private final Map<String, ModelUsageDefault> rows = new HashMap<>();
    private LlmGatewayService gateway;
    private GatewayPolicy policy;

    @BeforeEach
    void setUp() {
        gateway = new LlmGatewayService(providerRepository, policyRepository, mock(SecretCrypto.class),
                openAi, mock(CustomHttpLlmClient.class), mock(OutboundUrlValidator.class));
        gateway.setUsageRepository(usageRepository);
        policy = new GatewayPolicy();
        policy.setId(LlmGatewayService.POLICY_ID);
        policy.setDefaultProviderId("p-default");
        policy.setFallbackProviderId("p-fb");
        policy.setFailoverEnabled(true);
        when(policyRepository.findById(LlmGatewayService.POLICY_ID)).thenReturn(Optional.of(policy));
        when(policyRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(providerRepository.findAllByOrderByBuiltinDescCreatedAtAsc()).thenReturn(providers);
        when(providerRepository.findById(anyString())).thenAnswer(inv -> providers.stream()
                .filter(p -> p.getId().equals(inv.getArgument(0))).findFirst());
        when(usageRepository.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(rows.get(inv.<String>getArgument(0))));
        when(usageRepository.save(any())).thenAnswer(inv -> {
            ModelUsageDefault r = inv.getArgument(0);
            rows.put(r.getUsage(), r);
            return r;
        });
        providers.add(provider("p-default", "默认通道", "http://api.example.com/v1"));
        providers.add(provider("p-fb", "平台备用", "https://api.example.com/v1"));
        providers.add(provider("p-assist", "助手通道", "https://api.deepseek.com/v1"));
        providers.add(provider("p-bg", "后台通道", "http://192.168.46.253:8000/v1"));
        providers.add(provider("p-bg-fb", "后台备用", "http://127.0.0.1:8000/v1"));
        LlmProvider vision = provider("p-vl", "视觉通道", "https://dashscope.example.com/v1");
        vision.setModels("p-vl-model,qwen-vl-max");
        vision.setVisionModels("qwen-vl-max");
        providers.add(vision);
        LlmProvider off = provider("p-off", "停用通道", "https://x.example.com/v1");
        off.setEnabled(false);
        providers.add(off);
    }

    private static LlmProvider provider(String id, String name, String baseUrl) {
        LlmProvider p = new LlmProvider();
        p.setId(id);
        p.setName(name);
        p.setBaseUrl(baseUrl);
        p.setProtocol(LlmProtocolType.OPENAI);
        p.setApiKeyEncrypted("enc");
        p.setEnabled(true);
        p.setLastProbeStatus("SUCCESS");
        p.setDefaultModel(id + "-model");
        p.setModels(id + "-model," + id + "-large");
        return p;
    }

    private ModelUsageDefault row(String usage, String provider, String model, String fb, String fbModel) {
        ModelUsageDefault r = new ModelUsageDefault(usage);
        r.setProviderId(provider);
        r.setModel(model);
        r.setFallbackProviderId(fb);
        r.setFallbackModel(fbModel);
        rows.put(usage, r);
        return r;
    }

    @Test
    @DisplayName("没有新表的行时 AI 助手仍按旧字段走，行为和升级前一致")
    void assistantLegacyFieldsStillWork() {
        policy.setAssistantProviderId("p-assist");
        policy.setAssistantModel("p-assist-large");
        var r = gateway.resolveAssistantRoute().orElseThrow();
        assertThat(r.route().primary().getId()).isEqualTo("p-assist");
        assertThat(r.model()).isEqualTo("p-assist-large");
        assertThat(r.route().fallback().getId()).isEqualTo("p-fb");
        assertThat(r.fallbackModel()).isNull();
    }

    @Test
    @DisplayName("AI 助手一行优先于旧字段；这一行的备用通道和备用模型生效")
    void assistantRowWins() {
        policy.setAssistantProviderId("p-default");
        row("ASSISTANT", "p-assist", "p-assist-large", "p-bg", "p-bg-large");
        var r = gateway.resolveAssistantRoute().orElseThrow();
        assertThat(r.route().primary().getId()).isEqualTo("p-assist");
        assertThat(r.route().fallback().getId()).isEqualTo("p-bg");
        assertThat(r.fallbackModel()).isEqualTo("p-bg-large");
    }

    @Test
    @DisplayName("后台生成：设置了就用它，AI 助手不受影响；没设置时跟随 AI 助手")
    void backgroundUsesItsOwnDefault() {
        row("ASSISTANT", "p-assist", null, null, null);
        var before = gateway.resolveBackgroundRoute(null, null);
        assertThat(before.provider().getId()).isEqualTo("p-assist");

        row("BACKGROUND", "p-bg", "p-bg-large", "p-bg-fb", null);
        var after = gateway.resolveBackgroundRoute(null, null);
        assertThat(after.provider().getId()).isEqualTo("p-bg");
        assertThat(after.model()).isEqualTo("p-bg-large");
        assertThat(after.fallbackProvider().getId()).isEqualTo("p-bg-fb");
        assertThat(after.fallbackModel()).isEqualTo("p-bg-fb-model");
        assertThat(after.notice()).isNull();
        assertThat(gateway.resolveAssistantRoute().orElseThrow().route().primary().getId()).isEqualTo("p-assist");

        // 任务记录里存了通道 ID：和默认通道相同时仍带上备用
        var replay = gateway.resolveBackgroundRoute("p-bg", "p-bg-large");
        assertThat(replay.fallbackProvider().getId()).isEqualTo("p-bg-fb");
    }

    @Test
    @DisplayName("后台生成的默认通道停用后改用 AI 助手通道，并写明原因，不悄悄换别的云端通道")
    void backgroundUnavailableFallsBackWithNotice() {
        row("ASSISTANT", "p-assist", null, null, null);
        row("BACKGROUND", "p-off", null, null, null);
        var r = gateway.resolveBackgroundRoute(null, null);
        assertThat(r.provider().getId()).isEqualTo("p-assist");
        assertThat(r.notice()).contains("停用通道").contains("未启用").contains("改用 AI 助手通道");
    }

    @Test
    @DisplayName("后台调用主通道失败时用这一行的备用模型重试")
    void completeOnceFallsBack() {
        row("BACKGROUND", "p-bg", null, "p-bg-fb", "p-bg-fb-large");
        var route = gateway.resolveBackgroundRoute(null, null);
        when(openAi.chatWithTools(eq("http://192.168.46.253:8000/v1"), any(), any(), any(), anyBoolean(), any(), any(),
                any(), any(), anyInt(), anyInt())).thenThrow(new IllegalStateException("timeout"));
        when(openAi.chatWithTools(eq("http://127.0.0.1:8000/v1"), any(), eq("p-bg-fb-large"), any(), anyBoolean(), any(), any(),
                any(), any(), anyInt(), anyInt())).thenReturn(new OpenAiCompatibleClient.ChatResult("ok", 10, 2, 12));
        var c = gateway.completeOnce(route, List.of(), new com.shimeta.model.ChatGeneration(), 20000);
        assertThat(c.content()).isEqualTo("ok");
        assertThat(c.providerName()).isEqualTo("后台备用");
        assertThat(c.model()).isEqualTo("p-bg-fb-large");
    }

    @Test
    @DisplayName("图片识别只能选标记了「支持图片输入」的模型；没设置时不调用视觉模型，也不回退到对话通道")
    void visionRequiresImageInput() {
        assertThat(gateway.resolveVisionRoute()).isEmpty();
        assertThatThrownBy(() -> gateway.saveUsageDefault("VISION",
                new LlmGatewayService.UsageDefaultRequest("p-vl", "p-vl-model", null, null), "u1"))
                .hasMessageContaining("还不是图片理解模型");
        assertThatThrownBy(() -> gateway.saveUsageDefault("VISION",
                new LlmGatewayService.UsageDefaultRequest("p-vl", "qwen-vl-max", null, null), "u1"))
                .hasMessageContaining("看图测试还没通过");
        providers.get(5).setVisionProbe("{\"qwen-vl-max\":{\"status\":\"SUCCESS\"}}");
        gateway.saveUsageDefault("VISION", new LlmGatewayService.UsageDefaultRequest("p-vl", "qwen-vl-max", null, null), "u1");
        var r = gateway.resolveVisionRoute().orElseThrow();
        assertThat(r.provider().getId()).isEqualTo("p-vl");
        assertThat(r.model()).isEqualTo("qwen-vl-max");
        assertThat(gateway.visionModels(providers.get(5))).containsExactly("qwen-vl-max");
    }

    @Test
    @DisplayName("保存 AI 助手一行时同步旧字段；旧接口保存时同步新行")
    void assistantRowAndLegacyStayInSync() {
        gateway.saveUsageDefault("ASSISTANT", new LlmGatewayService.UsageDefaultRequest("p-assist", "p-assist-large", null, null), "u1");
        assertThat(policy.getAssistantProviderId()).isEqualTo("p-assist");
        assertThat(policy.getAssistantModel()).isEqualTo("p-assist-large");

        GatewayPolicy incoming = new GatewayPolicy();
        incoming.setDefaultProviderId("p-default");
        incoming.setAssistantProviderId("p-bg");
        gateway.savePolicy(incoming);
        assertThat(rows.get("ASSISTANT").getProviderId()).isEqualTo("p-bg");
        assertThat(rows.get("ASSISTANT").getModel()).isNull();
    }

    @Test
    @DisplayName("校验：模型要在通道列表里、备用不能等于主通道、对话不能清空")
    void validation() {
        assertThatThrownBy(() -> gateway.saveUsageDefault("BACKGROUND",
                new LlmGatewayService.UsageDefaultRequest("p-bg", "nope", null, null), "u1")).hasMessageContaining("不在通道");
        assertThatThrownBy(() -> gateway.saveUsageDefault("BACKGROUND",
                new LlmGatewayService.UsageDefaultRequest("p-bg", null, "p-bg", null), "u1")).hasMessageContaining("不能和主通道相同");
        assertThatThrownBy(() -> gateway.saveUsageDefault("CHAT",
                new LlmGatewayService.UsageDefaultRequest(null, null, null, null), "u1")).hasMessageContaining("必须设置");
        assertThatThrownBy(() -> gateway.saveUsageDefault("X", null, "u1")).hasMessageContaining("不认识");
    }

    @Test
    @DisplayName("列表：四行，显示实际会用的模型、来源和是否本地；停用通道标出原因")
    void usageViews() {
        row("BACKGROUND", "p-bg", null, null, null);
        row("ASSISTANT", "p-off", null, null, null);
        List<LlmGatewayService.UsageDefaultView> views = gateway.usageDefaults();
        assertThat(views).extracting(LlmGatewayService.UsageDefaultView::usage)
                .containsExactly("CHAT", "ASSISTANT", "BACKGROUND", "VISION");
        var assistant = views.get(1);
        assertThat(assistant.status()).isEqualTo("UNAVAILABLE");
        assertThat(assistant.statusMessage()).contains("未启用").contains("跟随对话");
        assertThat(assistant.effectiveProvider()).isEqualTo("默认通道");
        var bg = views.get(2);
        assertThat(bg.effectiveProvider()).isEqualTo("后台通道");
        assertThat(bg.effectiveLocal()).isTrue();
        assertThat(bg.effectiveSource()).isEqualTo("本行设置");
        assertThat(views.get(3).effectiveSource()).contains("只用 OCR");
    }

    @Test
    @DisplayName("图片理解页：添加模型（不在列表里时一并加入）、看图测试记录结果、正在用作默认时不能移除")
    void visionModelPage() {
        LlmProvider bg = providers.get(3);
        var added = gateway.addVisionModel("p-bg", "qwen2.5-vl-7b");
        assertThat(added.model()).isEqualTo("qwen2.5-vl-7b");
        assertThat(bg.getModels()).contains("qwen2.5-vl-7b");
        assertThat(gateway.visionModels(bg)).containsExactly("qwen2.5-vl-7b");

        when(openAi.chatWithTools(eq("http://192.168.46.253:8000/v1"), any(), eq("qwen2.5-vl-7b"), any(), anyBoolean(), any(), any(),
                any(), any(), anyInt(), anyInt())).thenReturn(new OpenAiCompatibleClient.ChatResult("红色的圆形", 50, 4, 54));
        var tested = gateway.testVisionModel("p-bg", "qwen2.5-vl-7b");
        assertThat(tested.probeStatus()).isEqualTo("SUCCESS");
        assertThat(tested.local()).isTrue();
        assertThat(gateway.visionModelViews()).extracting(LlmGatewayService.VisionModelView::model)
                .contains("qwen2.5-vl-7b", "qwen-vl-max");

        when(openAi.chatWithTools(eq("http://192.168.46.253:8000/v1"), any(), eq("qwen2.5-vl-7b"), any(), anyBoolean(), any(), any(),
                any(), any(), anyInt(), anyInt())).thenReturn(new OpenAiCompatibleClient.ChatResult("一个蓝色方块", 50, 4, 54));
        assertThat(gateway.testVisionModel("p-bg", "qwen2.5-vl-7b").probeStatus()).isEqualTo("WRONG");
        assertThatThrownBy(() -> gateway.saveUsageDefault("VISION",
                new LlmGatewayService.UsageDefaultRequest("p-bg", "qwen2.5-vl-7b", null, null), "u1")).hasMessageContaining("看图测试还没通过");
        when(openAi.chatWithTools(eq("http://192.168.46.253:8000/v1"), any(), eq("qwen2.5-vl-7b"), any(), anyBoolean(), any(), any(),
                any(), any(), anyInt(), anyInt())).thenReturn(new OpenAiCompatibleClient.ChatResult("红色圆形", 50, 4, 54));
        gateway.testVisionModel("p-bg", "qwen2.5-vl-7b");
        // 同一通道里的另一个看图模型可以做备用
        gateway.addVisionModel("p-bg", "qwen2.5-vl-3b");
        when(openAi.chatWithTools(eq("http://192.168.46.253:8000/v1"), any(), eq("qwen2.5-vl-3b"), any(), anyBoolean(), any(), any(),
                any(), any(), anyInt(), anyInt())).thenReturn(new OpenAiCompatibleClient.ChatResult("红圆", 50, 4, 54));
        gateway.testVisionModel("p-bg", "qwen2.5-vl-3b");
        gateway.saveUsageDefault("VISION", new LlmGatewayService.UsageDefaultRequest("p-bg", "qwen2.5-vl-7b", "p-bg", "qwen2.5-vl-3b"), "u1");
        assertThat(gateway.resolveVisionRoute().orElseThrow().fallbackModel()).isEqualTo("qwen2.5-vl-3b");
        assertThatThrownBy(() -> gateway.saveUsageDefault("VISION",
                new LlmGatewayService.UsageDefaultRequest("p-bg", "qwen2.5-vl-7b", "p-bg", "qwen2.5-vl-7b"), "u1")).hasMessageContaining("不能和默认模型相同");

        gateway.saveUsageDefault("VISION", new LlmGatewayService.UsageDefaultRequest("p-bg", "qwen2.5-vl-7b", null, null), "u1");
        assertThat(gateway.visionModelViews().stream().filter(v -> v.model().equals("qwen2.5-vl-7b")).findFirst().orElseThrow().isDefault()).isTrue();
        assertThatThrownBy(() -> gateway.removeVisionModel("p-bg", "qwen2.5-vl-7b")).hasMessageContaining("默认");

        gateway.removeVisionModel("p-vl", "qwen-vl-max");
        assertThat(gateway.visionModels(providers.get(5))).isEmpty();
        assertThat(LlmGatewayService.visionTestImage()).startsWith("data:image/png;base64,");
    }

    @Test
    @DisplayName("看图失败的常见报错翻成人话：没加载 mmproj、只接受文字")
    void visionErrorHints() {
        assertThat(LlmGatewayService.visionErrorHint("模型返回错误：image input is not supported - hint: you may need to provide the mmproj"))
                .contains("mmproj");
        assertThat(LlmGatewayService.visionErrorHint("HTTP 400 {\"error\":{\"message\":\"messages.content.type 参数非法，取值范围 ['text']\"}}"))
                .contains("只接受文字");
        assertThat(LlmGatewayService.visionErrorHint("timeout")).isEqualTo("调用失败");
    }

    @Test
    @DisplayName("本地 / 内网地址识别")
    void localEndpoint() {
        assertThat(LlmGatewayService.isLocalEndpoint("http://127.0.0.1:8001/v1")).isTrue();
        assertThat(LlmGatewayService.isLocalEndpoint("http://192.168.46.253:8000/v1")).isTrue();
        assertThat(LlmGatewayService.isLocalEndpoint("http://172.20.0.5/v1")).isTrue();
        assertThat(LlmGatewayService.isLocalEndpoint("https://api.deepseek.com/v1")).isFalse();
        assertThat(LlmGatewayService.isLocalEndpoint("http://172.32.0.1/v1")).isFalse();
    }
}
