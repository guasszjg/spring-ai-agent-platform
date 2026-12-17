package com.shimeta.service;

import com.shimeta.config.SecretCrypto;
import com.shimeta.config.OutboundUrlValidator;
import com.shimeta.model.ChatGeneration;
import com.shimeta.model.GatewayModelOption;
import com.shimeta.model.GatewayOverview;
import com.shimeta.model.GatewayPolicy;
import com.shimeta.model.GatewayProbeRequest;
import com.shimeta.model.GatewayProbeResult;
import com.shimeta.model.LlmProtocolType;
import com.shimeta.model.LlmProvider;
import com.shimeta.model.LlmProviderRequest;
import com.shimeta.model.LlmProviderType;
import com.shimeta.model.LlmProviderView;
import com.shimeta.repository.GatewayPolicyRepository;
import com.shimeta.repository.LlmProviderRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class LlmGatewayService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(LlmGatewayService.class);

    public static final String POLICY_ID = "default";

    private final LlmProviderRepository providerRepository;
    private final GatewayPolicyRepository policyRepository;
    private final SecretCrypto secretCrypto;
    private final OpenAiCompatibleClient openAiClient;
    private final CustomHttpLlmClient customHttpClient;
    private final OutboundUrlValidator outboundUrlValidator;

    public LlmGatewayService(LlmProviderRepository providerRepository,
                             GatewayPolicyRepository policyRepository,
                             SecretCrypto secretCrypto,
                             OpenAiCompatibleClient openAiClient,
                             CustomHttpLlmClient customHttpClient,
                             OutboundUrlValidator outboundUrlValidator) {
        this.providerRepository = providerRepository;
        this.policyRepository = policyRepository;
        this.secretCrypto = secretCrypto;
        this.openAiClient = openAiClient;
        this.customHttpClient = customHttpClient;
        this.outboundUrlValidator = outboundUrlValidator;
    }

    @Transactional
    public GatewayOverview overview() {
        List<LlmProviderView> providers = providerRepository.findAllByOrderByBuiltinDescCreatedAtAsc()
                .stream()
                .map(this::toView)
                .toList();
        GatewayOverview overview = new GatewayOverview();
        overview.setProviders(providers);
        overview.setPolicy(ensurePolicy());
        overview.setConfiguredCount((int) providers.stream().filter(LlmProviderView::isConfigured).count());
        overview.setEnabledCount((int) providers.stream().filter(LlmProviderView::isEnabled).count());
        overview.setReadyCount((int) providers.stream().filter(item -> item.isEnabled() && item.isConfigured()).count());
        return overview;
    }

    @Transactional
    public Map<String, String> activeRoute() {
        GatewayPolicy policy = ensurePolicy();
        String defaultId = policy.getDefaultProviderId();
        List<LlmProvider> providers = providerRepository.findAllByOrderByBuiltinDescCreatedAtAsc();
        LlmProvider primary = null;
        for (LlmProvider provider : providers) {
            if (Boolean.TRUE.equals(provider.getEnabled()) && hasKey(provider) && provider.getId().equals(defaultId)) {
                primary = provider;
                break;
            }
        }
        if (primary == null) {
            for (LlmProvider provider : providers) {
                if (Boolean.TRUE.equals(provider.getEnabled()) && hasKey(provider)) {
                    primary = provider;
                    break;
                }
            }
        }
        Map<String, String> route = new LinkedHashMap<>();
        route.put("channel", primary != null && primary.getName() != null ? primary.getName() : "");
        route.put("model", primary != null && primary.getDefaultModel() != null ? primary.getDefaultModel() : "");
        route.put("supportsTools", String.valueOf(primary == null || supportsTools(primary)));
        route.put("contextWindow", primary != null && primary.getContextWindow() != null
                ? String.valueOf(primary.getContextWindow()) : "");
        return route;
    }

    @Transactional
    public List<GatewayModelOption> listModels() {
        List<GatewayModelOption> options = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (LlmProvider provider : providerRepository.findAllByOrderByBuiltinDescCreatedAtAsc()) {
            boolean ready = Boolean.TRUE.equals(provider.getEnabled()) && hasKey(provider);
            for (String model : parseModels(provider)) {
                String key = model.toLowerCase(Locale.ROOT);
                if (!seen.add(key)) {
                    continue;
                }
                options.add(new GatewayModelOption(
                        model,
                        model + " · " + provider.getName(),
                        provider.getId(),
                        provider.getName(),
                        ready
                ));
            }
        }
        return options;
    }

    @Transactional
    public LlmProviderView create(LlmProviderRequest request) {
        LlmProviderType vendor = request.getVendor() != null ? request.getVendor() : LlmProviderType.CUSTOM;
        if (vendor != LlmProviderType.CUSTOM && providerRepository.countByVendor(vendor) > 0) {
            throw new IllegalArgumentException("该供应商通道已存在，请直接编辑现有配置");
        }
        LlmVendorCatalog.VendorPreset preset = LlmVendorCatalog.preset(vendor);
        LlmProvider provider = new LlmProvider();
        provider.setId("llm-" + UUID.randomUUID().toString().substring(0, 8));
        provider.setVendor(vendor);
        provider.setBuiltin(false);
        applyRequest(provider, request, preset, true);
        outboundUrlValidator.validateProviderBaseUrl(provider.getBaseUrl());
        return toView(providerRepository.save(provider));
    }

    @Transactional
    public LlmProviderView update(String id, LlmProviderRequest request) {
        LlmProvider provider = providerRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("未找到该模型通道"));
        LlmVendorCatalog.VendorPreset preset = LlmVendorCatalog.preset(provider.getVendor());
        applyRequest(provider, request, preset, false);
        outboundUrlValidator.validateProviderBaseUrl(provider.getBaseUrl());
        return toView(providerRepository.save(provider));
    }

    @Transactional
    public LlmProviderView toggleEnabled(String id, boolean enabled) {
        LlmProvider provider = providerRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("未找到该模型通道"));
        if (enabled && !hasKey(provider)) {
            String msg = provider.getProtocol() == LlmProtocolType.CUSTOM_HTTP
                    ? "请先配置接口地址与请求模板后再启用通道"
                    : "请先配置 API Key 或自定义请求头后再启用通道";
            throw new IllegalArgumentException(msg);
        }
        provider.setEnabled(enabled);
        return toView(providerRepository.save(provider));
    }

    @Transactional
    public void delete(String id) {
        LlmProvider provider = providerRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("未找到该模型通道"));
        if (Boolean.TRUE.equals(provider.getBuiltin())) {
            throw new IllegalArgumentException("内置官方通道不可删除，可清空密钥后停用");
        }
        GatewayPolicy policy = ensurePolicy();
        if (id.equals(policy.getDefaultProviderId())) {
            policy.setDefaultProviderId(null);
        }
        if (id.equals(policy.getFallbackProviderId())) {
            policy.setFallbackProviderId(null);
        }
        policyRepository.save(policy);
        providerRepository.delete(provider);
    }

    @Transactional
    public LlmProviderView probe(String id) {
        GatewayProbeResult result = testConnection(probeRequestFromProvider(id));
        LlmProvider provider = providerRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("未找到该模型通道"));
        provider.setLastProbeStatus(result.isSuccess() ? "SUCCESS" : "FAILED");
        provider.setLastProbeMessage(result.getMessage());
        provider.setLastProbeAt(LocalDateTime.now());
        return toView(providerRepository.save(provider));
    }

    @Transactional
    public GatewayProbeResult testConnection(GatewayProbeRequest request) {
        String baseUrl = request.getBaseUrl();
        String apiKey = request.getApiKey();
        Integer timeout = request.getTimeoutMs();
        String providerId = blankToNull(request.getProviderId());
        LlmProtocolType protocol = request.getProtocol();
        String customConfig = request.getCustomConfig();
        LlmProviderType vendor = request.getVendor();

        if (providerId != null) {
            LlmProvider provider = providerRepository.findById(providerId)
                    .orElseThrow(() -> new IllegalArgumentException("未找到该模型通道"));
            vendor = provider.getVendor();
            if (protocol == null) {
                protocol = provider.getProtocol();
            }
            if (customConfig == null || customConfig.isBlank()) {
                customConfig = provider.getCustomConfig();
            }
            if (baseUrl == null || baseUrl.isBlank()) {
                baseUrl = provider.getBaseUrl();
            }
            if (apiKey == null || apiKey.isBlank()) {
                apiKey = decryptKey(provider);
            }
            if (timeout == null) {
                timeout = provider.getTimeoutMs();
            }
        }

        if (protocol == null) {
            protocol = LlmProtocolType.OPENAI;
        }

        int timeoutMs = timeout != null ? timeout : 15000;
        OpenAiCompatibleClient.ProbeResult result;

        if (protocol == LlmProtocolType.CUSTOM_HTTP) {
            result = customHttpClient.probe(baseUrl, customConfig, timeoutMs);
        } else {
            if (baseUrl == null || baseUrl.isBlank()) {
                throw new IllegalArgumentException("请填写 Base URL");
            }
            Map<String, String> customHeaders = parseCustomHeaders(customConfig);
            if ((apiKey == null || apiKey.isBlank()) && customHeaders.isEmpty()) {
                throw new IllegalArgumentException("请填写 API Key 或配置自定义请求头后再测试");
            }
            outboundUrlValidator.validateProviderBaseUrl(baseUrl);
            String probeModel = request.getDefaultModel();
            if ((probeModel == null || probeModel.isBlank()) && providerId != null) {
                probeModel = providerRepository.findById(providerId).map(LlmProvider::getDefaultModel).orElse(null);
            }
            result = openAiClient.probe(baseUrl, apiKey, customHeaders, probeModel, timeoutMs);
        }

        List<String> models = withPresetModels(vendor, result.models());
        if (providerId != null && result.success() && !result.models().isEmpty()) {
            providerRepository.findById(providerId).ifPresent(provider -> {
                provider.setModels(String.join(",", models));
                if (provider.getDefaultModel() == null || provider.getDefaultModel().isBlank()
                        || models.stream().noneMatch(item -> item.equalsIgnoreCase(provider.getDefaultModel()))) {
                    provider.setDefaultModel(models.get(0));
                }
                provider.setLastProbeStatus("SUCCESS");
                provider.setLastProbeMessage(result.message());
                provider.setLastProbeAt(LocalDateTime.now());
                providerRepository.save(provider);
            });
        } else if (providerId != null && (request.getApiKey() == null || request.getApiKey().isBlank())) {
            providerRepository.findById(providerId).ifPresent(provider -> {
                provider.setLastProbeStatus(result.success() ? "SUCCESS" : "FAILED");
                provider.setLastProbeMessage(result.message());
                provider.setLastProbeAt(LocalDateTime.now());
                providerRepository.save(provider);
            });
        }

        return new GatewayProbeResult(result.success(), result.message(), models);
    }

    /**
     * 探测拿到的模型列表后面补上该厂商的预设模型：有些模型（如智谱 glm-4.7-flash）
     * 能调用，但厂商的模型列表接口不返回，只用接口结果会把它们冲掉。
     */
    static List<String> withPresetModels(LlmProviderType vendor, List<String> discovered) {
        if (discovered == null || discovered.isEmpty() || vendor == null || vendor == LlmProviderType.CUSTOM) {
            return discovered == null ? List.of() : discovered;
        }
        List<String> merged = new ArrayList<>(discovered);
        for (String preset : LlmVendorCatalog.preset(vendor).models()) {
            if (merged.stream().noneMatch(item -> item.equalsIgnoreCase(preset))) {
                merged.add(preset);
            }
        }
        return merged;
    }

    private GatewayProbeRequest probeRequestFromProvider(String id) {
        GatewayProbeRequest request = new GatewayProbeRequest();
        request.setProviderId(id);
        providerRepository.findById(id).ifPresent(provider -> {
            request.setProtocol(provider.getProtocol());
            request.setCustomConfig(provider.getCustomConfig());
            request.setBaseUrl(provider.getBaseUrl());
            request.setTimeoutMs(provider.getTimeoutMs());
            request.setDefaultModel(provider.getDefaultModel());
        });
        return request;
    }

    @Transactional
    public GatewayPolicy savePolicy(GatewayPolicy incoming) {
        GatewayPolicy policy = ensurePolicy();
        policy.setDefaultProviderId(blankToNull(incoming.getDefaultProviderId()));
        policy.setFallbackProviderId(blankToNull(incoming.getFallbackProviderId()));
        if (policy.getDefaultProviderId() != null && policy.getDefaultProviderId().equals(policy.getFallbackProviderId())) {
            throw new IllegalArgumentException("默认通道与降级通道不能相同");
        }
        if (incoming.getFailoverEnabled() != null) {
            policy.setFailoverEnabled(incoming.getFailoverEnabled());
        }
        if (incoming.getTimeoutMs() != null) {
            policy.setTimeoutMs(Math.max(3000, incoming.getTimeoutMs()));
        }
        if (incoming.getMaxRetries() != null) {
            policy.setMaxRetries(Math.max(0, Math.min(3, incoming.getMaxRetries())));
        }
        String assistantProviderId = blankToNull(incoming.getAssistantProviderId());
        String assistantModel = blankToNull(incoming.getAssistantModel());
        if (assistantProviderId != null) {
            LlmProvider provider = providerRepository.findById(assistantProviderId)
                    .orElseThrow(() -> new IllegalArgumentException("助手专用通道不存在"));
            List<String> models = parseModels(provider);
            if (assistantModel != null && !models.isEmpty()
                    && models.stream().noneMatch(m -> m.equalsIgnoreCase(assistantModel))) {
                throw new IllegalArgumentException("助手专用模型不在通道「" + provider.getName() + "」的模型列表中");
            }
        }
        policy.setAssistantProviderId(assistantProviderId);
        policy.setAssistantModel(assistantProviderId != null ? assistantModel : null);
        return policyRepository.save(policy);
    }

    /**
     * 平台 AI 助手的路由：配置了助手专用通道且可用时优先使用（模型为助手专用模型或该通道默认模型），
     * 降级通道沿用网关策略；专用通道不可用或未配置时回退到默认路由。
     */
    @Transactional
    public Optional<AssistantRoute> resolveAssistantRoute() {
        GatewayPolicy policy = ensurePolicy();
        String assistantProviderId = policy.getAssistantProviderId();
        if (assistantProviderId != null) {
            List<LlmProvider> all = providerRepository.findAllByOrderByBuiltinDescCreatedAtAsc();
            LlmProvider dedicated = findReady(all, assistantProviderId);
            if (dedicated != null) {
                LlmProvider fallback = Boolean.TRUE.equals(policy.getFailoverEnabled())
                        ? findReady(all, policy.getFallbackProviderId())
                        : null;
                if (fallback != null && fallback.getId().equals(dedicated.getId())) {
                    fallback = null;
                }
                int timeout = firstPositive(dedicated.getTimeoutMs(), policy.getTimeoutMs(), 30000);
                int retries = dedicated.getMaxRetries() != null
                        ? dedicated.getMaxRetries()
                        : (policy.getMaxRetries() != null ? policy.getMaxRetries() : 1);
                ResolvedRoute route = new ResolvedRoute(dedicated, fallback, timeout, retries, decryptKey(dedicated),
                        fallback != null ? decryptKey(fallback) : null);
                return Optional.of(new AssistantRoute(route, blankToNull(policy.getAssistantModel()), true));
            }
            log.warn("Assistant dedicated channel [{}] is not ready, falling back to the default route", assistantProviderId);
        }
        return resolveRoute(null).map(route -> new AssistantRoute(route, null, false));
    }

    /**
     * @param model     助手使用的模型（仅对主通道生效）；为空时用通道默认模型
     * @param dedicated 是否命中了助手专用通道
     */
    public record AssistantRoute(ResolvedRoute route, String model, boolean dedicated) {
    }

    @Transactional
    public Optional<ResolvedRoute> resolveRoute(String modelName) {
        List<LlmProvider> all = providerRepository.findAllByOrderByBuiltinDescCreatedAtAsc();
        GatewayPolicy policy = ensurePolicy();
        LlmProvider primary = findReady(all, policy.getDefaultProviderId());
        if (primary == null) {
            primary = findReadyByModel(all, modelName);
        }
        if (primary == null) {
            primary = all.stream().filter(this::isReady).findFirst().orElse(null);
        }
        if (primary == null) {
            return Optional.empty();
        }
        LlmProvider fallback = Boolean.TRUE.equals(policy.getFailoverEnabled())
                ? findReady(all, policy.getFallbackProviderId())
                : null;
        if (fallback != null && fallback.getId().equals(primary.getId())) {
            fallback = null;
        }
        int timeout = firstPositive(primary.getTimeoutMs(), policy.getTimeoutMs(), 30000);
        int retries = primary.getMaxRetries() != null
                ? primary.getMaxRetries()
                : (policy.getMaxRetries() != null ? policy.getMaxRetries() : 1);
        return Optional.of(new ResolvedRoute(primary, fallback, timeout, retries, decryptKey(primary),
                fallback != null ? decryptKey(fallback) : null));
    }

    // ==================== 智能体自选通道 ====================

    /**
     * 智能体对话的路由结果。
     *
     * @param model  主通道上使用的模型（可能不在通道模型列表里，调用时再按通道默认模型兜底）
     * @param notice 智能体选的通道当前不能用、已改用平台默认时给用户看的说明；正常时为空
     */
    public record AgentRoute(ResolvedRoute route, String model, String notice) {
    }

    /** 智能体能选的通道：已启用、配置了 Key、最近一次连通测试通过 */
    public boolean isSelectable(LlmProvider provider) {
        return provider != null && isReady(provider) && "SUCCESS".equalsIgnoreCase(provider.getLastProbeStatus());
    }

    private String unavailableReason(LlmProvider provider) {
        if (!Boolean.TRUE.equals(provider.getEnabled())) {
            return "未启用";
        }
        if (!hasKey(provider)) {
            return "未配置 API Key";
        }
        if (provider.getLastProbeStatus() == null || provider.getLastProbeStatus().isBlank()) {
            return "还没有做连通测试";
        }
        if (!"SUCCESS".equalsIgnoreCase(provider.getLastProbeStatus())) {
            return "最近一次连通测试未通过";
        }
        return null;
    }

    /**
     * 按智能体（或调试页草稿）选的通道解析路由。选的通道当前不能用时改用平台默认，并在 notice 里说明。
     * 备用通道选了就用，不受平台「自动降级」开关影响；没选时按平台降级设置。
     */
    @Transactional
    public Optional<AgentRoute> resolveAgentRoute(com.shimeta.model.AgentRouteChoice choice) {
        String primaryId = choice != null ? blankToNull(choice.getPrimaryProviderId()) : null;
        String fallbackId = choice != null ? blankToNull(choice.getFallbackProviderId()) : null;
        String modelName = choice != null ? choice.getModelName() : null;
        List<LlmProvider> all = providerRepository.findAllByOrderByBuiltinDescCreatedAtAsc();
        List<String> notices = new ArrayList<>();

        LlmProvider chosenPrimary = null;
        if (primaryId != null) {
            chosenPrimary = all.stream().filter(p -> primaryId.equals(p.getId())).findFirst().orElse(null);
            if (chosenPrimary == null) {
                notices.add("选择的主通道已被删除，本次使用平台默认通道");
            } else if (!isSelectable(chosenPrimary)) {
                notices.add("选择的主通道「" + chosenPrimary.getName() + "」" + unavailableReason(chosenPrimary)
                        + "，本次使用平台默认通道");
                chosenPrimary = null;
            }
        }
        Optional<ResolvedRoute> platform = resolveRoute(chosenPrimary != null ? null : modelName);
        LlmProvider primary = chosenPrimary != null ? chosenPrimary : platform.map(ResolvedRoute::primary).orElse(null);
        if (primary == null) {
            return Optional.empty();
        }

        LlmProvider fallback = null;
        boolean fallbackChosen = false;
        if (fallbackId != null) {
            LlmProvider candidate = all.stream().filter(p -> fallbackId.equals(p.getId())).findFirst().orElse(null);
            if (candidate == null) {
                notices.add("选择的备用通道已被删除，本次按平台降级设置");
            } else if (!isSelectable(candidate)) {
                notices.add("选择的备用通道「" + candidate.getName() + "」" + unavailableReason(candidate)
                        + "，本次按平台降级设置");
            } else {
                fallback = candidate;
                fallbackChosen = true;
            }
        }
        if (!fallbackChosen) {
            fallback = platform.map(ResolvedRoute::fallback).orElse(null);
        }
        if (fallback != null && fallback.getId().equals(primary.getId())) {
            fallback = null;
        }

        GatewayPolicy policy = ensurePolicy();
        int timeout = firstPositive(primary.getTimeoutMs(), policy.getTimeoutMs(), 30000);
        int retries = primary.getMaxRetries() != null
                ? primary.getMaxRetries()
                : (policy.getMaxRetries() != null ? policy.getMaxRetries() : 1);
        ResolvedRoute route = new ResolvedRoute(primary, fallback, timeout, retries, decryptKey(primary),
                fallback != null ? decryptKey(fallback) : null);
        // 用的是自己选的主通道时按选的模型；改用了平台默认时模型名多半不在默认通道里，调用时会用通道默认模型
        String model = chosenPrimary != null ? blankToNull(modelName) : modelName;
        if (!notices.isEmpty()) {
            log.warn("Agent route fallback: {}", String.join("；", notices));
        }
        return Optional.of(new AgentRoute(route, model, notices.isEmpty() ? null : String.join("；", notices)));
    }

    /**
     * 保存智能体的通道选择前校验：选了的通道必须当前可选，主备不能相同。
     * 模型不在主通道模型列表里时报错，避免发布后实际用的是另一个模型。
     */
    @Transactional
    public void validateAgentChoice(String primaryId, String fallbackId, String modelName) {
        String p = blankToNull(primaryId);
        String f = blankToNull(fallbackId);
        if (p != null && p.equals(f)) {
            throw new IllegalArgumentException("主通道和备用通道不能是同一个");
        }
        for (String id : java.util.Arrays.asList(p, f)) {
            if (id == null) {
                continue;
            }
            LlmProvider provider = providerRepository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("选择的模型通道不存在，请刷新后重新选择"));
            if (!isSelectable(provider)) {
                throw new IllegalArgumentException("模型通道「" + provider.getName() + "」" + unavailableReason(provider)
                        + "，不能选用");
            }
        }
        if (p != null && modelName != null && !modelName.isBlank()) {
            LlmProvider provider = providerRepository.findById(p).orElseThrow();
            if (parseModels(provider).stream().noneMatch(m -> m.equalsIgnoreCase(modelName.trim()))) {
                throw new IllegalArgumentException("模型「" + modelName.trim() + "」不在通道「" + provider.getName() + "」的模型列表中");
            }
        }
    }

    /** 调试页选通道用：所有已启用的通道（标出能否选）和平台默认路由 */
    @Transactional
    public com.shimeta.model.ChatRouteOptions chatRouteOptions() {
        List<com.shimeta.model.ChatRouteOptions.Channel> channels = new ArrayList<>();
        for (LlmProvider provider : providerRepository.findAllByOrderByBuiltinDescCreatedAtAsc()) {
            if (!Boolean.TRUE.equals(provider.getEnabled())) {
                continue;
            }
            channels.add(new com.shimeta.model.ChatRouteOptions.Channel(
                    provider.getId(),
                    provider.getName(),
                    provider.getVendor(),
                    provider.getDefaultModel(),
                    parseModels(provider),
                    supportsTools(provider),
                    isWebSearchEnabled(provider),
                    provider.getContextWindow(),
                    isSelectable(provider),
                    unavailableReason(provider),
                    provider.getLastProbeStatus(),
                    provider.getLastProbeAt()));
        }
        Optional<ResolvedRoute> platform = resolveRoute(null);
        com.shimeta.model.ChatRouteOptions.PlatformRoute platformRoute = platform
                .map(r -> new com.shimeta.model.ChatRouteOptions.PlatformRoute(
                        r.primary().getId(),
                        r.primary().getName(),
                        r.primary().getDefaultModel(),
                        r.fallback() != null ? r.fallback().getId() : null,
                        r.fallback() != null ? r.fallback().getName() : null))
                .orElse(null);
        return new com.shimeta.model.ChatRouteOptions(channels, platformRoute);
    }

    /** 调试页「测试」的最短间隔（每个用户），避免连点产生调用费用 */
    static final long CHANNEL_TEST_INTERVAL_MS = 3000;
    private final Map<String, Long> lastChannelTestAt = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 用当前配置真实调用一次模型，看现在能不能用。只返回结果，不改动通道的测试状态（那是管理员在模型网关里维护的）。
     *
     * @param userKey 限制调用频率用的用户标识
     */
    public com.shimeta.model.ChatRouteOptions.TestResult testChannel(String providerId, String model, String userKey) {
        LlmProvider provider = providerRepository.findById(providerId)
                .orElseThrow(() -> new IllegalArgumentException("未找到该模型通道"));
        if (!isSelectable(provider)) {
            throw new IllegalArgumentException("模型通道「" + provider.getName() + "」" + unavailableReason(provider));
        }
        long now = System.currentTimeMillis();
        String key = (userKey == null ? "" : userKey);
        Long last = lastChannelTestAt.get(key);
        if (last != null && now - last < CHANNEL_TEST_INTERVAL_MS) {
            throw new IllegalStateException("测试太频繁，请稍后再试");
        }
        lastChannelTestAt.put(key, now);

        String usedModel = model != null && parseModels(provider).stream().anyMatch(m -> m.equalsIgnoreCase(model.trim()))
                ? model.trim() : provider.getDefaultModel();
        ChatGeneration generation = new ChatGeneration();
        generation.setTemperature(0.0);
        generation.setMaxTokens(16);
        generation.setThinking(false);
        generation.setProviderProtocol(provider.getProtocol());
        List<Map<String, Object>> messages = List.of(Map.of("role", "user", "content", "请只回复：OK"));
        int timeout = Math.min(firstPositive(provider.getTimeoutMs(), 30000), 30000);
        long start = System.currentTimeMillis();
        try {
            OpenAiCompatibleClient.ChatResult result = provider.getProtocol() == LlmProtocolType.CUSTOM_HTTP
                    ? customHttpClient.chat(provider, messages, generation, timeout)
                    : openAiClient.chatWithTools(provider.getBaseUrl(), decryptKey(provider), usedModel,
                    parseCustomHeaders(provider.getCustomConfig()), false, messages, List.of(), null, generation, timeout, 1);
            long latency = System.currentTimeMillis() - start;
            String reply = result != null && result.content() != null ? result.content().trim() : "";
            if (reply.length() > 60) {
                reply = reply.substring(0, 60) + "…";
            }
            String message = reply.isEmpty()
                    ? "通道可以调用，但模型没有返回正文（可能被思考或长度限制占满）"
                    : "可以使用，用时 " + latency + " ms";
            return new com.shimeta.model.ChatRouteOptions.TestResult(true, message, latency, usedModel, reply);
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (reason.length() > 300) {
                reason = reason.substring(0, 300) + "…";
            }
            log.info("Channel test failed: channel={}, model={}, reason={}", provider.getName(), usedModel, reason);
            return new com.shimeta.model.ChatRouteOptions.TestResult(false, reason, latency, usedModel, null);
        }
    }

    /** 后台任务（问答对提取等）调用一次模型的结果 */
    public record Completion(String content, int promptTokens, int completionTokens, String providerName, String model) {
    }

    /** 后台任务用的通道：指定了就用指定的（须可选），否则用 AI 助手通道，再否则用平台默认通道 */
    public record BackgroundRoute(LlmProvider provider, String model) {
    }

    @Transactional
    public BackgroundRoute resolveBackgroundRoute(String providerId, String model) {
        LlmProvider provider;
        String usedModel = blankToNull(model);
        if (providerId != null && !providerId.isBlank()) {
            provider = providerRepository.findById(providerId)
                    .orElseThrow(() -> new IllegalArgumentException("未找到该模型通道"));
            if (!isSelectable(provider)) {
                throw new IllegalArgumentException("模型通道「" + provider.getName() + "」" + unavailableReason(provider));
            }
        } else {
            var assistant = resolveAssistantRoute().orElseThrow(() -> new IllegalArgumentException("没有可用的模型通道，请先在模型网关配置"));
            provider = assistant.route().primary();
            if (usedModel == null) {
                usedModel = assistant.model();
            }
        }
        final String wanted = usedModel == null ? "" : usedModel.trim();
        if (wanted.isEmpty() || parseModels(provider).stream().noneMatch(m -> m.equalsIgnoreCase(wanted))) {
            usedModel = provider.getDefaultModel();
        } else {
            usedModel = wanted;
        }
        return new BackgroundRoute(provider, usedModel);
    }

    /** 不带工具、不流式地调用一次模型 */
    public Completion completeOnce(BackgroundRoute route, List<Map<String, Object>> messages, ChatGeneration generation,
                                   int timeoutMs) {
        LlmProvider provider = route.provider();
        generation.setProviderProtocol(provider.getProtocol());
        int timeout = Math.max(5000, Math.min(firstPositive(provider.getTimeoutMs(), timeoutMs), timeoutMs));
        OpenAiCompatibleClient.ChatResult result = provider.getProtocol() == LlmProtocolType.CUSTOM_HTTP
                ? customHttpClient.chat(provider, messages, generation, timeout)
                : openAiClient.chatWithTools(provider.getBaseUrl(), decryptKey(provider), route.model(),
                parseCustomHeaders(provider.getCustomConfig()), false, messages, List.of(), null, generation, timeout, 1);
        if (result == null) {
            throw new IllegalStateException("模型没有返回内容");
        }
        return new Completion(result.content(), result.promptTokens(), result.completionTokens(), provider.getName(), route.model());
    }

    public String decryptKey(LlmProvider provider) {
        if (provider == null || provider.getApiKeyEncrypted() == null) {
            return null;
        }
        return secretCrypto.decrypt(provider.getApiKeyEncrypted());
    }

    private void applyRequest(LlmProvider provider, LlmProviderRequest request,
                              LlmVendorCatalog.VendorPreset preset, boolean creating) {
        if (request.getName() != null && !request.getName().isBlank()) {
            provider.setName(request.getName().trim());
        } else if (creating) {
            provider.setName(preset.name());
        }
        if (request.getBaseUrl() != null && !request.getBaseUrl().isBlank()) {
            provider.setBaseUrl(OpenAiCompatibleClient.normalizeBase(request.getBaseUrl()));
        } else if (creating) {
            provider.setBaseUrl(preset.baseUrl());
        }
        if (request.getDefaultModel() != null && !request.getDefaultModel().isBlank()) {
            provider.setDefaultModel(request.getDefaultModel().trim());
        } else if (creating) {
            provider.setDefaultModel(preset.defaultModel());
        }
        if (request.getModels() != null) {
            provider.setModels(normalizeModelCsv(request.getModels()));
        } else if (creating) {
            provider.setModels(String.join(",", preset.models()));
        }
        if (request.getTimeoutMs() != null) {
            provider.setTimeoutMs(Math.max(3000, request.getTimeoutMs()));
        }
        if (request.getMaxRetries() != null) {
            provider.setMaxRetries(Math.max(0, Math.min(3, request.getMaxRetries())));
        }
        if (request.getRemark() != null) {
            provider.setRemark(request.getRemark().trim());
        }
        if (request.getSupportsTools() != null) {
            provider.setSupportsTools(request.getSupportsTools());
        }
        if (request.getSupportsToolChoiceRequired() != null) {
            provider.setSupportsToolChoiceRequired(request.getSupportsToolChoiceRequired());
        }
        if (request.getModelSizeTier() != null && !request.getModelSizeTier().isBlank()) {
            provider.setModelSizeTier(normalizeModelSizeTier(request.getModelSizeTier()));
        }
        if (request.getContextWindow() != null) {
            provider.setContextWindow(normalizeContextWindow(request.getContextWindow()));
        }
        if (request.getProtocol() != null) {
            provider.setProtocol(request.getProtocol());
        } else if (creating && provider.getProtocol() == null) {
            provider.setProtocol(LlmProtocolType.OPENAI);
        }
        if (request.getCustomConfig() != null) {
            provider.setCustomConfig(request.getCustomConfig());
        }
        if (request.getApiKey() != null && !request.getApiKey().isBlank()) {
            provider.setApiKeyEncrypted(secretCrypto.encrypt(request.getApiKey().trim()));
            provider.setLastProbeStatus("UNTESTED");
            provider.setLastProbeMessage("密钥已更新，待探测");
            provider.setLastProbeAt(null);
        }
        if (request.getEnabled() != null) {
            if (Boolean.TRUE.equals(request.getEnabled()) && !hasKey(provider)) {
                String msg = provider.getProtocol() == LlmProtocolType.CUSTOM_HTTP
                        ? "请先配置接口地址与请求模板后再启用通道"
                        : "请先配置 API Key 或自定义请求头后再启用通道";
                throw new IllegalArgumentException(msg);
            }
            provider.setEnabled(request.getEnabled());
        } else if (creating) {
            provider.setEnabled(false);
        }
    }

    private GatewayPolicy ensurePolicy() {
        return policyRepository.findById(POLICY_ID).orElseGet(() -> {
            GatewayPolicy policy = new GatewayPolicy();
            policy.setId(POLICY_ID);
            policy.setFailoverEnabled(true);
            policy.setTimeoutMs(30000);
            policy.setMaxRetries(1);
            policy.setDefaultProviderId("llm-deepseek");
            return policyRepository.save(policy);
        });
    }

    private LlmProviderView toView(LlmProvider provider) {
        LlmProviderView view = new LlmProviderView();
        view.setId(provider.getId());
        view.setVendor(provider.getVendor());
        view.setProtocol(provider.getProtocol());
        view.setCustomConfig(provider.getCustomConfig());
        view.setName(provider.getName());
        view.setBaseUrl(provider.getBaseUrl());
        boolean configured = hasKey(provider);
        view.setConfigured(configured);
        String decryptedKey = decryptQuietly(provider);
        if (decryptedKey != null && !decryptedKey.isBlank()) {
            view.setApiKeyMasked(maskKey(decryptedKey));
        } else if (hasCustomHeaders(provider.getCustomConfig())) {
            view.setApiKeyMasked("[自定义Header鉴权]");
        } else {
            view.setApiKeyMasked("");
        }
        view.setDefaultModel(provider.getDefaultModel());
        view.setModels(provider.getModels());
        view.setModelList(parseModels(provider));
        view.setEnabled(Boolean.TRUE.equals(provider.getEnabled()));
        view.setBuiltin(Boolean.TRUE.equals(provider.getBuiltin()));
        view.setTimeoutMs(provider.getTimeoutMs());
        view.setMaxRetries(provider.getMaxRetries());
        view.setRemark(provider.getRemark());
        view.setSupportsTools(supportsTools(provider));
        view.setSupportsToolChoiceRequired(supportsToolChoiceRequired(provider));
        view.setModelSizeTier(effectiveModelSizeTier(provider));
        view.setSupportsAssistantAgentMode(supportsAssistantAgentMode(provider));
        view.setContextWindow(provider.getContextWindow());
        view.setLastProbeStatus(provider.getLastProbeStatus());
        view.setLastProbeMessage(provider.getLastProbeMessage());
        view.setLastProbeAt(provider.getLastProbeAt());
        view.setUpdatedAt(provider.getUpdatedAt());
        return view;
    }

    private String decryptQuietly(LlmProvider provider) {
        try {
            return decryptKey(provider);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * DeepSeek 联网搜索工具使用的 Key：取模型网关里 DeepSeek 官方通道的 Key（优先已启用的通道）。
     * 没有配置 DeepSeek 通道时返回 null。
     */
    public String deepSeekApiKey() {
        return providerRepository.findAll().stream()
                .filter(p -> p.getVendor() == LlmProviderType.DEEPSEEK)
                .filter(p -> p.getApiKeyEncrypted() != null && !p.getApiKeyEncrypted().isBlank())
                .sorted(java.util.Comparator.comparing((LlmProvider p) -> !Boolean.TRUE.equals(p.getEnabled())))
                .map(this::decryptKey)
                .filter(key -> key != null && !key.isBlank())
                .findFirst()
                .orElse(null);
    }

    public boolean hasKey(LlmProvider provider) {
        if (provider == null) {
            return false;
        }
        if (provider.getProtocol() == LlmProtocolType.CUSTOM_HTTP) {
            return (provider.getCustomConfig() != null && !provider.getCustomConfig().isBlank())
                    || (provider.getBaseUrl() != null && !provider.getBaseUrl().isBlank());
        }
        if (provider.getApiKeyEncrypted() != null && !provider.getApiKeyEncrypted().isBlank()) {
            return true;
        }
        return hasCustomHeaders(provider.getCustomConfig());
    }

    public static boolean hasCustomHeaders(String customConfigJson) {
        if (customConfigJson == null || customConfigJson.isBlank()) {
            return false;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(customConfigJson);
            com.fasterxml.jackson.databind.JsonNode headers = node.has("headers") ? node.path("headers") : node;
            return headers.isObject() && headers.size() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isWebSearchEnabled(LlmProvider provider) {
        if (provider == null) {
            return false;
        }
        // 只有通道里明确勾选了「启用服务端原生联网搜索」才开启。原生联网由供应商按次计费，
        // 不再按接口地址或模型名自动开启，避免在管理员不知情的情况下产生费用
        return isWebSearchEnabled(provider.getCustomConfig());
    }

    public static boolean isWebSearchEnabled(String customConfigJson) {
        if (customConfigJson == null || customConfigJson.isBlank()) {
            return false;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(customConfigJson);
            if (node.has("webSearch") && node.get("webSearch").asBoolean()) {
                return true;
            }
            if (node.has("enable_search") && node.get("enable_search").asBoolean()) {
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    public static Map<String, String> parseCustomHeaders(String customConfigJson) {
        Map<String, String> map = new LinkedHashMap<>();
        if (customConfigJson == null || customConfigJson.isBlank()) {
            return map;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(customConfigJson);
            com.fasterxml.jackson.databind.JsonNode headers = node.has("headers") ? node.path("headers") : node;
            if (headers.isObject()) {
                headers.fields().forEachRemaining(entry -> {
                    if (entry.getValue().isTextual() || entry.getValue().isNumber() || entry.getValue().isBoolean()) {
                        map.put(entry.getKey(), entry.getValue().asText());
                    }
                });
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private boolean isReady(LlmProvider provider) {
        return Boolean.TRUE.equals(provider.getEnabled()) && hasKey(provider);
    }

    private LlmProvider findReady(List<LlmProvider> all, String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        return all.stream().filter(item -> id.equals(item.getId()) && isReady(item)).findFirst().orElse(null);
    }

    private LlmProvider findReadyByModel(List<LlmProvider> all, String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return null;
        }
        String wanted = modelName.trim();
        return all.stream()
                .filter(this::isReady)
                .filter(item -> parseModels(item).stream().anyMatch(model -> model.equalsIgnoreCase(wanted)))
                .findFirst()
                .orElse(null);
    }

    private List<String> parseModels(LlmProvider provider) {
        LinkedHashSet<String> models = new LinkedHashSet<>();
        if (provider.getDefaultModel() != null && !provider.getDefaultModel().isBlank()) {
            models.add(provider.getDefaultModel().trim());
        }
        if (provider.getModels() != null && !provider.getModels().isBlank()) {
            Arrays.stream(provider.getModels().split("[,，\\n]"))
                    .map(String::trim)
                    .filter(item -> !item.isEmpty())
                    .forEach(models::add);
        }
        if (models.isEmpty() && provider.getProtocol() == LlmProtocolType.CUSTOM_HTTP) {
            models.add(provider.getName());
        }
        return new ArrayList<>(models);
    }

    private String normalizeModelCsv(String raw) {
        return Arrays.stream(raw.split("[,，\\n]"))
                .map(String::trim)
                .filter(item -> !item.isEmpty())
                .collect(Collectors.joining(","));
    }

    private String maskKey(String key) {
        if (key == null || key.isBlank()) {
            return "";
        }
        String value = key.trim();
        if (value.length() <= 8) {
            return "****";
        }
        return value.substring(0, 4) + "****" + value.substring(value.length() - 4);
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private int firstPositive(Integer... values) {
        for (Integer value : values) {
            if (value != null && value > 0) {
                return value;
            }
        }
        return 30000;
    }

    /** 允许的最小上下文窗口；更小的值留不出输出空间，按不限制处理会更糟，所以抬到这个值 */
    static final int MIN_CONTEXT_WINDOW = 1024;
    static final int MAX_CONTEXT_WINDOW = 2_000_000;

    /** 0 或负数表示清空（不限制） */
    static Integer normalizeContextWindow(Integer value) {
        if (value == null || value <= 0) {
            return null;
        }
        return Math.max(MIN_CONTEXT_WINDOW, Math.min(MAX_CONTEXT_WINDOW, value));
    }

    /**
     * 通道是否支持工具调用。管理员明确设置过的以设置为准；没设置过的（升级前就有的通道）保持原来的行为：
     * 自定义 HTTP 通道本来就不发工具，其余照常发送。新建的自定义通道由页面默认不勾选。
     */
    public static boolean supportsTools(LlmProvider provider) {
        if (provider == null) {
            return false;
        }
        if (provider.getSupportsTools() != null) {
            return provider.getSupportsTools();
        }
        return provider.getProtocol() != LlmProtocolType.CUSTOM_HTTP;
    }

    /** 通道是否支持强制工具调用（tool_choice=required）：未显式设置时，OpenAI 兼容云端通道默认支持，Ollama 与自定义 HTTP 默认不支持。 */
    public static boolean supportsToolChoiceRequired(LlmProvider provider) {
        if (!supportsTools(provider)) {
            return false;
        }
        if (provider.getSupportsToolChoiceRequired() != null) {
            return provider.getSupportsToolChoiceRequired();
        }
        return provider.getProtocol() == LlmProtocolType.OPENAI;
    }

    public static final String TIER_UNDER_7B = "SMALL_UNDER_7B";
    public static final String TIER_7B_PLUS = "STANDARD_7B_PLUS";

    /** 归一化模型规模档位：只接受 SMALL_UNDER_7B 或 STANDARD_7B_PLUS。 */
    public static String normalizeModelSizeTier(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (TIER_UNDER_7B.equals(upper) || "UNDER_7B".equals(upper) || "SMALL".equals(upper)) {
            return TIER_UNDER_7B;
        }
        return TIER_7B_PLUS;
    }

    /** 通道生效的模型规模档位：管理员明确设置过的以设置为准；否则 Ollama 默认小于 7B，云端 OpenAI 兼容通道默认 7B 及以上。 */
    public static String effectiveModelSizeTier(LlmProvider provider) {
        if (provider == null) {
            return TIER_UNDER_7B;
        }
        String explicit = normalizeModelSizeTier(provider.getModelSizeTier());
        if (explicit != null) {
            return explicit;
        }
        return provider.getProtocol() == LlmProtocolType.OLLAMA ? TIER_UNDER_7B : TIER_7B_PLUS;
    }

    /**
     * 平台 AI 助手执行模式（4.8）准入判断：仅对「支持工具调用」且「模型规模 ≥ 7B」的通道开放执行模式；
     * 小于 7B 或不支持工具调用的通道只开放问答模式。
     */
    public static boolean supportsAssistantAgentMode(LlmProvider provider) {
        return provider != null && supportsTools(provider) && TIER_7B_PLUS.equals(effectiveModelSizeTier(provider));
    }

    public record ResolvedRoute(
            LlmProvider primary,
            LlmProvider fallback,
            int timeoutMs,
            int maxRetries,
            String primaryKey,
            String fallbackKey
    ) {
    }
}
