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

    // ==================== 按用途设置默认模型（v2.1.0 U） ====================

    public static final String USAGE_CHAT = "CHAT";
    public static final String USAGE_ASSISTANT = "ASSISTANT";
    public static final String USAGE_BACKGROUND = "BACKGROUND";
    public static final String USAGE_VISION = "VISION";
    public static final List<String> USAGES = List.of(USAGE_CHAT, USAGE_ASSISTANT, USAGE_BACKGROUND, USAGE_VISION);

    private com.shimeta.repository.ModelUsageDefaultRepository usageRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUsageRepository(com.shimeta.repository.ModelUsageDefaultRepository usageRepository) {
        this.usageRepository = usageRepository;
    }

    private Optional<com.shimeta.model.ModelUsageDefault> usageRow(String usage) {
        if (usageRepository == null) {
            return Optional.empty();
        }
        return usageRepository.findById(usage).filter(r -> r.getProviderId() != null && !r.getProviderId().isBlank());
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
        // 旧字段写入时同步到「按用途设置」的 AI 助手一行（备用设置保留）
        if (usageRepository != null) {
            com.shimeta.model.ModelUsageDefault row = usageRepository.findById(USAGE_ASSISTANT)
                    .orElse(new com.shimeta.model.ModelUsageDefault(USAGE_ASSISTANT));
            row.setProviderId(assistantProviderId);
            row.setModel(policy.getAssistantModel());
            if (assistantProviderId == null) {
                row.setFallbackProviderId(null);
                row.setFallbackModel(null);
            }
            usageRepository.save(row);
        }
        return policyRepository.save(policy);
    }

    /**
     * 平台 AI 助手的路由：配置了助手专用通道且可用时优先使用（模型为助手专用模型或该通道默认模型），
     * 降级通道沿用网关策略；专用通道不可用或未配置时回退到默认路由。
     */
    @Transactional
    public Optional<AssistantRoute> resolveAssistantRoute() {
        GatewayPolicy policy = ensurePolicy();
        // 「按用途设置」的 AI 助手一行优先；没有这一行时读旧字段
        Optional<com.shimeta.model.ModelUsageDefault> row = usageRow(USAGE_ASSISTANT);
        String assistantProviderId = row.map(com.shimeta.model.ModelUsageDefault::getProviderId)
                .orElse(policy.getAssistantProviderId());
        String assistantModel = row.isPresent() ? row.get().getModel() : policy.getAssistantModel();
        String rowFallbackId = row.map(com.shimeta.model.ModelUsageDefault::getFallbackProviderId).orElse(null);
        String rowFallbackModel = row.map(com.shimeta.model.ModelUsageDefault::getFallbackModel).orElse(null);
        if (assistantProviderId != null) {
            List<LlmProvider> all = providerRepository.findAllByOrderByBuiltinDescCreatedAtAsc();
            LlmProvider dedicated = findReady(all, assistantProviderId);
            if (dedicated != null) {
                // 这一行设了备用就用它的备用；没设时沿用网关的降级设置
                LlmProvider fallback = rowFallbackId != null ? findReady(all, rowFallbackId)
                        : Boolean.TRUE.equals(policy.getFailoverEnabled())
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
                return Optional.of(new AssistantRoute(route, blankToNull(assistantModel), true,
                        fallback != null && rowFallbackId != null ? blankToNull(rowFallbackModel) : null));
            }
            log.warn("Assistant dedicated channel [{}] is not ready, falling back to the default route", assistantProviderId);
        }
        return resolveRoute(null).map(route -> new AssistantRoute(route, null, false));
    }

    /**
     * @param model     助手使用的模型（仅对主通道生效）；为空时用通道默认模型
     * @param dedicated 是否命中了助手专用通道
     */
    public record AssistantRoute(ResolvedRoute route, String model, boolean dedicated, String fallbackModel) {
        public AssistantRoute(ResolvedRoute route, String model, boolean dedicated) {
            this(route, model, dedicated, null);
        }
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

    /** 智能体对话实际用的主通道：自选的优先，否则按平台默认路由 */
    public Optional<LlmProvider> chatProvider(String primaryProviderId, String modelName) {
        if (primaryProviderId != null && !primaryProviderId.isBlank()) {
            Optional<LlmProvider> own = providerRepository.findById(primaryProviderId);
            if (own.isPresent()) {
                return own;
            }
        }
        return resolveRoute(modelName).map(ResolvedRoute::primary);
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
        if ("UNTESTED".equalsIgnoreCase(provider.getLastProbeStatus())) {
            return "还没做连通测试";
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
                    provider.getLastProbeAt(),
                    isLocalEndpoint(provider.getBaseUrl())));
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

    /**
     * 后台任务用的通道：指定了就用指定的（须可选），否则用「按用途设置」的后台生成默认，再否则用 AI 助手通道、平台默认通道。
     * notice 说明设置的默认通道不可用、改用了哪个（写进任务记录）；fallback 是这一行设置的备用模型。
     */
    public record BackgroundRoute(LlmProvider provider, String model, LlmProvider fallbackProvider, String fallbackModel,
                                  String notice) {
        public BackgroundRoute(LlmProvider provider, String model) {
            this(provider, model, null, null, null);
        }
    }

    @Transactional
    public BackgroundRoute resolveBackgroundRoute(String providerId, String model) {
        LlmProvider provider;
        LlmProvider fallbackProvider = null;
        String fallbackModel = null;
        String notice = null;
        String usedModel = blankToNull(model);
        if (providerId != null && !providerId.isBlank()) {
            provider = providerRepository.findById(providerId)
                    .orElseThrow(() -> new IllegalArgumentException("未找到该模型通道"));
            if (!isSelectable(provider)) {
                throw new IllegalArgumentException("模型通道「" + provider.getName() + "」" + unavailableReason(provider));
            }
            // 任务记录里存的是当时解析出的通道：和「后台生成」默认通道相同时，沿用那一行的备用
            Optional<com.shimeta.model.ModelUsageDefault> row = usageRow(USAGE_BACKGROUND);
            if (row.isPresent() && provider.getId().equals(row.get().getProviderId()) && row.get().getFallbackProviderId() != null) {
                LlmProvider fb = providerRepository.findById(row.get().getFallbackProviderId()).filter(this::isSelectable).orElse(null);
                if (fb != null && !fb.getId().equals(provider.getId())) {
                    fallbackProvider = fb;
                    fallbackModel = pickModel(fb, row.get().getFallbackModel());
                }
            }
        } else {
            provider = null;
            Optional<com.shimeta.model.ModelUsageDefault> row = usageRow(USAGE_BACKGROUND);
            if (row.isPresent()) {
                LlmProvider set = providerRepository.findById(row.get().getProviderId()).orElse(null);
                if (set != null && isSelectable(set)) {
                    provider = set;
                    if (usedModel == null) {
                        usedModel = row.get().getModel();
                    }
                    LlmProvider fb = row.get().getFallbackProviderId() == null ? null
                            : providerRepository.findById(row.get().getFallbackProviderId()).filter(this::isSelectable).orElse(null);
                    if (fb != null && fb.getId().equals(set.getId())) {
                        fb = null;
                    }
                    fallbackProvider = fb;
                    fallbackModel = fb == null ? null : pickModel(fb, row.get().getFallbackModel());
                } else {
                    notice = "后台生成默认通道「" + (set == null ? row.get().getProviderId() + "（已删除）" : set.getName()) + "」"
                            + (set == null ? "" : unavailableReason(set)) + "，改用 AI 助手通道";
                    log.warn("Background usage default unavailable: {}", notice);
                }
            }
            if (provider == null) {
                var assistant = resolveAssistantRoute().orElseThrow(() -> new IllegalArgumentException("没有可用的模型通道，请先在模型网关配置"));
                provider = assistant.route().primary();
                if (usedModel == null) {
                    usedModel = assistant.model();
                }
            }
        }
        return new BackgroundRoute(provider, pickModel(provider, usedModel), fallbackProvider, fallbackModel, notice);
    }

    /** 模型在通道的模型列表里就用它，否则用通道默认模型 */
    private String pickModel(LlmProvider provider, String model) {
        final String wanted = model == null ? "" : model.trim();
        if (wanted.isEmpty() || parseModels(provider).stream().noneMatch(m -> m.equalsIgnoreCase(wanted))) {
            return provider.getDefaultModel();
        }
        return wanted;
    }

    /** 不带工具、不流式地调用一次模型 */
    public Completion completeOnce(BackgroundRoute route, List<Map<String, Object>> messages, ChatGeneration generation,
                                   int timeoutMs) {
        try {
            return completeOnce(route.provider(), route.model(), messages, generation, timeoutMs);
        } catch (RuntimeException e) {
            if (route.fallbackProvider() == null) {
                throw e;
            }
            log.warn("Background call on [{}] failed ({}), retrying on fallback [{}]", route.provider().getName(),
                    e.getMessage(), route.fallbackProvider().getName());
            return completeOnce(route.fallbackProvider(), route.fallbackModel(), messages, generation, timeoutMs);
        }
    }

    private Completion completeOnce(LlmProvider provider, String model, List<Map<String, Object>> messages,
                                    ChatGeneration generation, int timeoutMs) {
        generation.setProviderProtocol(provider.getProtocol());
        int timeout = Math.max(5000, Math.min(firstPositive(provider.getTimeoutMs(), timeoutMs), timeoutMs));
        OpenAiCompatibleClient.ChatResult result = provider.getProtocol() == LlmProtocolType.CUSTOM_HTTP
                ? customHttpClient.chat(provider, messages, generation, timeout)
                : openAiClient.chatWithTools(provider.getBaseUrl(), decryptKey(provider), model,
                parseCustomHeaders(provider.getCustomConfig()), false, messages, List.of(), null, generation, timeout, 1);
        if (result == null) {
            throw new IllegalStateException("模型没有返回内容");
        }
        return new Completion(result.content(), result.promptTokens(), result.completionTokens(), provider.getName(), model);
    }

    // ==================== 模型能力检测（v4.0 步骤 01） ====================

    static final int JSON_ROUNDS = 10;

    /** 地址、默认模型、上下文窗口变了，检测结果就过期 */
    static String capabilitySignature(LlmProvider p) {
        return Integer.toHexString(java.util.Objects.hash(p.getBaseUrl(), p.getDefaultModel(), p.getContextWindow()));
    }

    /** 用固定题（不含业务数据）测：结构化 JSON 稳定性、工具调用、长上下文。会真的调用模型 */
    public LlmProviderView probeCapabilities(String id) {
        LlmProvider p = providerRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("未找到通道"));
        String model = pickModel(p, p.getDefaultModel());
        int timeout = Math.max(5000, Math.min(firstPositive(p.getTimeoutMs(), 60_000), 120_000));
        List<Map<String, Object>> items = new ArrayList<>();
        int ok = 0;
        String lastError = null;
        for (int i = 0; i < JSON_ROUNDS; i++) {
            try {
                String reply = ask(p, model, "只输出一个 JSON 对象，不要解释，不要代码块。格式："
                        + "{\"count\": " + (i + 1) + ", \"tags\": [\"甲\", \"乙\"], \"done\": true}", timeout);
                ok += validProbeJson(reply, i + 1) ? 1 : 0;
            } catch (RuntimeException e) {
                lastError = e.getMessage();
            }
        }
        items.add(item("json", "结构化输出", ok == JSON_ROUNDS,
                ok + "/" + JSON_ROUNDS + " 次格式正确" + (lastError == null ? "" : "；" + truncate(lastError, 120))));
        if (p.getProtocol() == LlmProtocolType.CUSTOM_HTTP) {
            items.add(item("tools", "工具调用", false, "自定义接口不支持工具调用"));
        } else {
            try {
                boolean called = openAiClient.probeToolCall(p.getBaseUrl(), decryptKey(p), model,
                        parseCustomHeaders(p.getCustomConfig()), timeout);
                items.add(item("tools", "工具调用", called, called ? "按要求调用了工具" : "没有调用工具"));
            } catch (RuntimeException e) {
                items.add(item("tools", "工具调用", false, truncate(e.getMessage(), 160)));
            }
        }
        Integer window = p.getContextWindow();
        if (window == null || window <= 0) {
            items.add(item("context", "长上下文", false, "没有填上下文窗口，未检测"));
        } else {
            try {
                // 一句填充约 20 token，凑到窗口的 80%，口令放在中间
                int lines = Math.max(10, (int) (window * 0.8 / 20));
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < lines; i++) {
                    sb.append(i == lines / 2 ? "本次口令是 7391-QK，请记住。\n" : "这是第 " + i + " 行填充内容，与问题无关。\n");
                }
                String reply = ask(p, model, sb + "\n上面给出的口令是什么？只回答口令。", timeout);
                boolean found = reply != null && reply.contains("7391");
                items.add(item("context", "长上下文", found,
                        (found ? "找到了" : "没找到") + "窗口 80% 处内容里的口令（窗口 " + window + "）"));
            } catch (RuntimeException e) {
                items.add(item("context", "长上下文", false, truncate(e.getMessage(), 160)));
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("at", LocalDateTime.now().withNano(0).toString());
        result.put("model", model);
        result.put("signature", capabilitySignature(p));
        result.put("items", items);
        try {
            p.setCapabilityProbe(VISION_JSON.writeValueAsString(result));
        } catch (Exception e) {
            throw new IllegalStateException("保存检测结果失败: " + e.getMessage());
        }
        return toView(providerRepository.save(p));
    }

    private String ask(LlmProvider p, String model, String prompt, int timeout) {
        ChatGeneration generation = new ChatGeneration();
        generation.setTemperature(0.0);
        generation.setMaxTokens(256);
        return completeOnce(p, model, List.of(Map.of("role", "user", "content", prompt)), generation, timeout).content();
    }

    static boolean validProbeJson(String reply, int count) {
        if (reply == null) {
            return false;
        }
        String s = reply.strip();
        if (!s.startsWith("{") || !s.endsWith("}")) {
            return false;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode n = VISION_JSON.readTree(s);
            return n.path("count").asInt(-1) == count && n.path("tags").size() == 2 && n.path("done").asBoolean(false);
        } catch (Exception e) {
            return false;
        }
    }

    private static Map<String, Object> item(String key, String label, boolean ok, String detail) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("label", label);
        m.put("ok", ok);
        m.put("detail", detail);
        return m;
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
        if (request.getVisionModels() != null) {
            String vision = normalizeModelCsv(request.getVisionModels());
            provider.setVisionModels(vision == null || vision.isBlank() ? null : vision);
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
        view.setVisionModelList(visionModels(provider));
        view.setLastProbeStatus(provider.getLastProbeStatus());
        view.setLastProbeMessage(provider.getLastProbeMessage());
        view.setLastProbeAt(provider.getLastProbeAt());
        view.setUpdatedAt(provider.getUpdatedAt());
        view.setCapabilityProbe(provider.getCapabilityProbe());
        view.setCapabilityStale(provider.getCapabilityProbe() != null
                && !provider.getCapabilityProbe().contains("\"signature\":\"" + capabilitySignature(provider) + "\""));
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

    // ==================== 按用途设置默认模型：查询、保存、图片识别路由 ====================

    /** 通道里支持图片输入的模型（只保留在模型列表里的） */
    public List<String> visionModels(LlmProvider provider) {
        if (provider == null || provider.getVisionModels() == null || provider.getVisionModels().isBlank()) {
            return List.of();
        }
        List<String> all = parseModels(provider);
        return Arrays.stream(provider.getVisionModels().split("[,，\\n]"))
                .map(String::trim)
                .filter(m -> !m.isEmpty())
                .filter(m -> all.stream().anyMatch(x -> x.equalsIgnoreCase(m)))
                .distinct()
                .toList();
    }

    private boolean supportsVision(LlmProvider provider, String model) {
        String m = model == null || model.isBlank() ? provider.getDefaultModel() : model;
        return m != null && visionModels(provider).stream().anyMatch(x -> x.equalsIgnoreCase(m.trim()));
    }

    /** 图片识别用的模型；没设置或不可用时为空（调用方只用 OCR，不回退到对话通道） */
    public record VisionRoute(LlmProvider provider, String model, LlmProvider fallbackProvider, String fallbackModel) {
    }

    @Transactional
    public Optional<VisionRoute> resolveVisionRoute() {
        Optional<com.shimeta.model.ModelUsageDefault> row = usageRow(USAGE_VISION);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        LlmProvider p = providerRepository.findById(row.get().getProviderId()).orElse(null);
        String model = p == null ? null : pickModel(p, row.get().getModel());
        LlmProvider fb = row.get().getFallbackProviderId() == null ? null
                : providerRepository.findById(row.get().getFallbackProviderId()).orElse(null);
        String fbModel = fb == null ? null : pickModel(fb, row.get().getFallbackModel());
        boolean primaryOk = p != null && isSelectable(p) && supportsVision(p, model);
        boolean fallbackOk = fb != null && isSelectable(fb) && supportsVision(fb, fbModel)
                && !(fb.getId().equals(p == null ? null : p.getId()) && fbModel != null && fbModel.equalsIgnoreCase(model));
        if (primaryOk) {
            return Optional.of(new VisionRoute(p, model, fallbackOk ? fb : null, fallbackOk ? fbModel : null));
        }
        if (fallbackOk) {
            return Optional.of(new VisionRoute(fb, fbModel, null, null));
        }
        return Optional.empty();
    }

    /**
     * 图文知识库识别图片用的模型：知识库单独选了通道时只用它（不可用就是没有），否则按「图片识别」默认。
     */
    @Transactional
    public Optional<VisionRoute> resolveVisionRoute(String providerId, String model) {
        if (blankToNull(providerId) == null) {
            return resolveVisionRoute();
        }
        LlmProvider p = providerRepository.findById(providerId.trim()).orElse(null);
        String m = p == null ? null : pickModel(p, model);
        if (p != null && isSelectable(p) && supportsVision(p, m)) {
            return Optional.of(new VisionRoute(p, m, null, null));
        }
        return Optional.empty();
    }

    /** 发一张图给图片识别模型：温度 0、关闭思考、限制输出长度；主模型失败时换备用 */
    public Completion recognizeImage(VisionRoute route, String prompt, String dataUri, int maxTokens, int timeoutMs) {
        List<Map<String, Object>> content = List.of(
                Map.of("type", "text", "text", prompt),
                Map.of("type", "image_url", "image_url", Map.of("url", dataUri)));
        List<Map<String, Object>> messages = List.of(Map.of("role", "user", "content", content));
        try {
            return completeOnce(route.provider(), route.model(), messages, visionGeneration(maxTokens), timeoutMs);
        } catch (RuntimeException e) {
            if (route.fallbackProvider() == null) {
                throw e;
            }
            log.warn("Image recognition on [{}] failed ({}), retrying on fallback [{}]", route.provider().getName(),
                    e.getMessage(), route.fallbackProvider().getName());
            return completeOnce(route.fallbackProvider(), route.fallbackModel(), messages, visionGeneration(maxTokens), timeoutMs);
        }
    }

    private static ChatGeneration visionGeneration(int maxTokens) {
        ChatGeneration g = new ChatGeneration();
        g.setTemperature(0.0);
        g.setMaxTokens(maxTokens);
        g.setThinking(false);
        return g;
    }

    // ==================== 图片理解模型页（模型网关 › 图片理解） ====================

    /** 图片理解模型列表的一行：哪个通道的哪个模型、能不能用、最近一次看图测试、是不是默认 / 备用 */
    public record VisionModelView(String providerId, String providerName, String model, boolean providerReady,
                                  String unavailableReason, boolean local, String probeStatus, String probeMessage,
                                  Long probeLatencyMs, String probeAt, boolean isDefault, boolean isFallback) {
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper VISION_JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Object>> visionProbes(LlmProvider p) {
        if (p.getVisionProbe() == null || p.getVisionProbe().isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return VISION_JSON.readValue(p.getVisionProbe(), LinkedHashMap.class);
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    @Transactional
    public List<VisionModelView> visionModelViews() {
        Optional<com.shimeta.model.ModelUsageDefault> row = usageRow(USAGE_VISION);
        List<VisionModelView> out = new ArrayList<>();
        for (LlmProvider p : providerRepository.findAllByOrderByBuiltinDescCreatedAtAsc()) {
            for (String m : visionModels(p)) {
                out.add(visionView(p, m, row.orElse(null)));
            }
        }
        return out;
    }

    private VisionModelView visionView(LlmProvider p, String model, com.shimeta.model.ModelUsageDefault row) {
        Map<String, Object> probe = visionProbes(p).get(model.toLowerCase(Locale.ROOT));
        String primaryModel = row == null ? null : (row.getModel() == null ? p.getDefaultModel() : row.getModel());
        String fallbackModel = row == null ? null : (row.getFallbackModel() == null ? p.getDefaultModel() : row.getFallbackModel());
        boolean isDefault = row != null && p.getId().equals(row.getProviderId()) && model.equalsIgnoreCase(String.valueOf(primaryModel));
        boolean isFallback = row != null && p.getId().equals(row.getFallbackProviderId()) && model.equalsIgnoreCase(String.valueOf(fallbackModel));
        return new VisionModelView(p.getId(), p.getName(), model, isSelectable(p), unavailableReason(p),
                isLocalEndpoint(p.getBaseUrl()),
                probe == null ? null : (String) probe.get("status"),
                probe == null ? null : (String) probe.get("message"),
                probe == null || probe.get("latencyMs") == null ? null : ((Number) probe.get("latencyMs")).longValue(),
                probe == null ? null : (String) probe.get("at"),
                isDefault, isFallback);
    }

    /** 把某个通道里的模型标记为图片理解模型；模型不在通道列表里时一并加进去 */
    @Transactional
    public VisionModelView addVisionModel(String providerId, String model) {
        LlmProvider p = requireProvider(blankToNull(providerId) == null ? "" : providerId, "通道");
        if (p.getProtocol() == LlmProtocolType.CUSTOM_HTTP) {
            throw new IllegalArgumentException("自定义 HTTP 通道不支持图片输入，请选 OpenAI 兼容通道");
        }
        String m = blankToNull(model);
        if (m == null) {
            throw new IllegalArgumentException("请填写模型名称");
        }
        if (parseModels(p).stream().noneMatch(x -> x.equalsIgnoreCase(m))) {
            String models = p.getModels() == null || p.getModels().isBlank() ? m : p.getModels() + "," + m;
            p.setModels(normalizeModelCsv(models));
        }
        List<String> vision = new ArrayList<>(visionModels(p));
        if (vision.stream().noneMatch(x -> x.equalsIgnoreCase(m))) {
            vision.add(m);
        }
        p.setVisionModels(String.join(",", vision));
        providerRepository.save(p);
        return visionView(p, m, usageRow(USAGE_VISION).orElse(null));
    }

    /** 取消标记；正在被用作默认或备用时先要换掉 */
    @Transactional
    public void removeVisionModel(String providerId, String model) {
        LlmProvider p = requireProvider(providerId, "通道");
        VisionModelView v = visionView(p, model, usageRow(USAGE_VISION).orElse(null));
        if (v.isDefault() || v.isFallback()) {
            throw new IllegalArgumentException("「" + model + "」正在作为图片识别的" + (v.isDefault() ? "默认" : "备用")
                    + "模型，请先把" + (v.isDefault() ? "默认" : "备用") + "换成别的模型");
        }
        List<String> vision = new ArrayList<>(visionModels(p));
        vision.removeIf(x -> x.equalsIgnoreCase(model));
        p.setVisionModels(vision.isEmpty() ? null : String.join(",", vision));
        Map<String, Map<String, Object>> probes = visionProbes(p);
        probes.remove(model.toLowerCase(Locale.ROOT));
        p.setVisionProbe(writeProbes(probes));
        providerRepository.save(p);
    }

    private String writeProbes(Map<String, Map<String, Object>> probes) {
        if (probes.isEmpty()) {
            return null;
        }
        try {
            return VISION_JSON.writeValueAsString(probes);
        } catch (Exception e) {
            return null;
        }
    }

    /** 看图测试用的图：白底上一个红色实心圆，不依赖字体，板端无字体也能生成 */
    static String visionTestImage() {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(160, 120, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = img.createGraphics();
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, 160, 120);
        g.setColor(new java.awt.Color(220, 30, 30));
        g.fillOval(40, 20, 80, 80);
        g.dispose();
        try (java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            javax.imageio.ImageIO.write(img, "png", out);
            return "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("生成测试图片失败：" + e.getMessage(), e);
        }
    }

    /**
     * 真实发一张图给模型：问图里是什么颜色的什么形状，答出「红」和「圆」算通过。
     * 结果记在通道上（按模型），图片理解页和「按用途设置」都显示最近一次结果。
     */
    @Transactional
    public VisionModelView testVisionModel(String providerId, String model) {
        LlmProvider p = requireProvider(providerId, "通道");
        if (!isReady(p)) {
            throw new IllegalArgumentException("通道「" + p.getName() + "」" + unavailableReason(p));
        }
        String m = blankToNull(model) == null ? p.getDefaultModel() : model.trim();
        List<Map<String, Object>> content = List.of(
                Map.of("type", "text", "text", "图片里画的是什么颜色的什么形状？只用不超过十个字回答。"),
                Map.of("type", "image_url", "image_url", Map.of("url", visionTestImage())));
        List<Map<String, Object>> messages = List.of(Map.of("role", "user", "content", content));
        String status;
        String message;
        long start = System.currentTimeMillis();
        try {
            ChatGeneration generation = new ChatGeneration();
            Completion c = completeOnce(p, m, messages, generation, 30000);
            String reply = c.content() == null ? "" : c.content().strip();
            if (reply.contains("红") && reply.contains("圆")) {
                status = "SUCCESS";
                message = "认出了图片：" + truncate(reply, 40);
            } else if (reply.isEmpty()) {
                status = "FAILED";
                message = "模型没有返回内容";
            } else {
                status = "WRONG";
                message = "有回复但没认对（应为红色圆形）：" + truncate(reply, 40);
            }
        } catch (RuntimeException e) {
            status = "FAILED";
            String raw = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            message = visionErrorHint(raw) + "（" + truncate(raw, 120) + "）";
        }
        long latency = System.currentTimeMillis() - start;
        Map<String, Map<String, Object>> probes = visionProbes(p);
        Map<String, Object> probe = new LinkedHashMap<>();
        probe.put("status", status);
        probe.put("message", message);
        probe.put("latencyMs", latency);
        probe.put("at", LocalDateTime.now().withNano(0).toString());
        probes.put(m.toLowerCase(Locale.ROOT), probe);
        p.setVisionProbe(writeProbes(probes));
        // 模型有回复就说明通道是通的：还没做过连通测试（如在图片理解页新建的通道）或上次没通过时，记为连通正常
        if (("SUCCESS".equals(status) || "WRONG".equals(status)) && !"SUCCESS".equalsIgnoreCase(p.getLastProbeStatus())) {
            p.setLastProbeStatus("SUCCESS");
            p.setLastProbeMessage("看图测试有回复，连通正常");
            p.setLastProbeAt(LocalDateTime.now());
        }
        providerRepository.save(p);
        return visionView(p, m, usageRow(USAGE_VISION).orElse(null));
    }

    /** 常见的「不支持图片」报错翻成一句人话 */
    static String visionErrorHint(String raw) {
        String s = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if (s.contains("mmproj")) {
            return "这个部署没有加载视觉模块（mmproj），不能看图";
        }
        if (s.contains("image input is not supported") || s.contains("['text']") || s.contains("[\"text\"]")
                || s.contains("image_url") && (s.contains("not supported") || s.contains("invalid") || s.contains("非法"))
                || s.contains("content.type")) {
            return "这个模型只接受文字，不支持图片";
        }
        return "调用失败";
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 保存一行的请求；providerId 为空表示清空（对话用途不能清空） */
    public record UsageDefaultRequest(String providerId, String model, String fallbackProviderId, String fallbackModel) {
    }

    /** 页面上的一行：设置、状态和实际会用的模型 */
    public record UsageDefaultView(String usage, String label, String requirement, String whenUnset, String usedBy,
                                   String providerId, String providerName, String model,
                                   String fallbackProviderId, String fallbackProviderName, String fallbackModel,
                                   String status, String statusMessage, String warning,
                                   String effectiveProvider, String effectiveModel, String effectiveSource,
                                   Boolean effectiveLocal, String lastProbeStatus, LocalDateTime lastProbeAt,
                                   LocalDateTime updatedAt) {
    }

    private static final Map<String, String[]> USAGE_META = Map.of(
            USAGE_CHAT, new String[]{"对话", "无", "必须设置（即默认通道）", "智能体未单独选通道时"},
            USAGE_ASSISTANT, new String[]{"AI 助手", "建议支持工具调用", "跟随对话", "平台 AI 助手"},
            USAGE_BACKGROUND, new String[]{"后台生成", "无", "跟随 AI 助手", "问答对提取、相似问法生成、文档分块补充索引"},
            USAGE_VISION, new String[]{"图片识别", "必须支持图片输入", "不调用视觉模型，只用 OCR", "图文知识库、图片数据集"});

    @Transactional
    public List<UsageDefaultView> usageDefaults() {
        List<UsageDefaultView> out = new ArrayList<>();
        for (String usage : USAGES) {
            out.add(usageView(usage));
        }
        return out;
    }

    private UsageDefaultView usageView(String usage) {
        String[] meta = USAGE_META.get(usage);
        GatewayPolicy policy = ensurePolicy();
        String providerId;
        String model = null;
        String fallbackId;
        String fallbackModel = null;
        LocalDateTime updatedAt;
        if (USAGE_CHAT.equals(usage)) {
            providerId = policy.getDefaultProviderId();
            fallbackId = Boolean.TRUE.equals(policy.getFailoverEnabled()) ? policy.getFallbackProviderId() : null;
            updatedAt = policy.getUpdatedAt();
        } else {
            com.shimeta.model.ModelUsageDefault row = usageRepository == null ? null : usageRepository.findById(usage).orElse(null);
            if (row == null && USAGE_ASSISTANT.equals(usage)) {
                providerId = policy.getAssistantProviderId();
                model = policy.getAssistantModel();
                updatedAt = policy.getUpdatedAt();
            } else {
                providerId = row == null ? null : blankToNull(row.getProviderId());
                model = row == null ? null : row.getModel();
                updatedAt = row == null ? null : row.getUpdatedAt();
            }
            fallbackId = row == null ? null : blankToNull(row.getFallbackProviderId());
            fallbackModel = row == null ? null : row.getFallbackModel();
        }
        LlmProvider p = providerId == null ? null : providerRepository.findById(providerId).orElse(null);
        LlmProvider fb = fallbackId == null ? null : providerRepository.findById(fallbackId).orElse(null);
        String status;
        String message = null;
        String warning = null;
        if (providerId == null) {
            status = "UNSET";
        } else if (p == null) {
            status = "UNAVAILABLE";
            message = "所选通道已删除，按「" + meta[2] + "」处理";
        } else if (unavailableReason(p) != null) {
            status = "UNAVAILABLE";
            message = "通道「" + p.getName() + "」" + unavailableReason(p) + "，按「" + meta[2] + "」处理";
        } else if (USAGE_VISION.equals(usage) && !supportsVision(p, model)) {
            status = "UNAVAILABLE";
            message = "模型没有标记「支持图片输入」，按「" + meta[2] + "」处理";
        } else {
            status = "OK";
        }
        if (p != null && USAGE_ASSISTANT.equals(usage) && !supportsTools(p)) {
            warning = "这个通道没有开「支持工具调用」，AI 助手只能用问答模式";
        }

        String effProvider = null;
        String effModel = null;
        String source;
        Boolean local = null;
        try {
            switch (usage) {
                case USAGE_CHAT -> {
                    var r = resolveRoute(null);
                    if (r.isPresent()) {
                        effProvider = r.get().primary().getName();
                        effModel = r.get().primary().getDefaultModel();
                        local = isLocalEndpoint(r.get().primary().getBaseUrl());
                    }
                    source = "默认通道";
                }
                case USAGE_ASSISTANT -> {
                    var r = resolveAssistantRoute();
                    if (r.isPresent()) {
                        effProvider = r.get().route().primary().getName();
                        effModel = pickModel(r.get().route().primary(), r.get().model());
                        local = isLocalEndpoint(r.get().route().primary().getBaseUrl());
                    }
                    source = r.isPresent() && r.get().dedicated() ? "本行设置" : "跟随对话";
                }
                case USAGE_BACKGROUND -> {
                    BackgroundRoute r = resolveBackgroundRoute(null, null);
                    effProvider = r.provider().getName();
                    effModel = r.model();
                    local = isLocalEndpoint(r.provider().getBaseUrl());
                    source = "OK".equals(status) ? "本行设置" : "跟随 AI 助手";
                }
                default -> {
                    var r = resolveVisionRoute();
                    if (r.isPresent()) {
                        effProvider = r.get().provider().getName();
                        effModel = r.get().model();
                        local = isLocalEndpoint(r.get().provider().getBaseUrl());
                        source = r.get().provider().getId().equals(providerId) ? "本行设置" : "本行备用";
                    } else {
                        source = "不调用视觉模型，只用 OCR";
                    }
                }
            }
        } catch (RuntimeException e) {
            source = "没有可用的模型通道";
        }
        return new UsageDefaultView(usage, meta[0], meta[1], meta[2], meta[3],
                providerId, p == null ? null : p.getName(), model,
                fallbackId, fb == null ? null : fb.getName(), fallbackModel,
                status, message, warning, effProvider, effModel, source, local,
                p == null ? null : p.getLastProbeStatus(), p == null ? null : p.getLastProbeAt(), updatedAt);
    }

    /** 保存一行。对话用途写回网关策略的默认 / 降级通道；AI 助手同步写旧字段。 */
    @Transactional
    public UsageDefaultView saveUsageDefault(String usage, UsageDefaultRequest req, String actorId) {
        String u = usage == null ? "" : usage.trim().toUpperCase(Locale.ROOT);
        if (!USAGES.contains(u)) {
            throw new IllegalArgumentException("不认识的用途：" + usage);
        }
        String providerId = req == null ? null : blankToNull(req.providerId());
        String fallbackId = req == null ? null : blankToNull(req.fallbackProviderId());
        String model = req == null ? null : blankToNull(req.model());
        String fallbackModel = req == null ? null : blankToNull(req.fallbackModel());
        // 图片识别的备用可以是同一通道里的另一个模型；其他用途的备用要换通道
        if (providerId != null && providerId.equals(fallbackId)
                && !(USAGE_VISION.equals(u) && model != null && fallbackModel != null && !model.equalsIgnoreCase(fallbackModel))) {
            throw new IllegalArgumentException(USAGE_VISION.equals(u) ? "备用模型不能和默认模型相同" : "备用通道不能和主通道相同");
        }
        if (USAGE_CHAT.equals(u)) {
            if (providerId == null) {
                throw new IllegalArgumentException("对话必须设置默认通道");
            }
            requireProvider(providerId, "默认通道");
            if (fallbackId != null) {
                requireProvider(fallbackId, "备用通道");
            }
            GatewayPolicy policy = ensurePolicy();
            policy.setDefaultProviderId(providerId);
            policy.setFallbackProviderId(fallbackId);
            policyRepository.save(policy);
            return usageView(u);
        }
        if (usageRepository == null) {
            throw new IllegalStateException("按用途设置默认模型未启用");
        }
        com.shimeta.model.ModelUsageDefault row = usageRepository.findById(u).orElse(new com.shimeta.model.ModelUsageDefault(u));
        if (providerId == null) {
            row.setProviderId(null);
            row.setModel(null);
            row.setFallbackProviderId(null);
            row.setFallbackModel(null);
        } else {
            LlmProvider p = requireProvider(providerId, "通道");
            model = checkModel(p, model, u);
            LlmProvider fb = fallbackId == null ? null : requireProvider(fallbackId, "备用通道");
            fallbackModel = fb == null ? null : checkModel(fb, fallbackModel, u);
            row.setProviderId(providerId);
            row.setModel(model);
            row.setFallbackProviderId(fallbackId);
            row.setFallbackModel(fallbackModel);
        }
        row.setUpdatedBy(actorId);
        usageRepository.save(row);
        if (USAGE_ASSISTANT.equals(u)) {
            GatewayPolicy policy = ensurePolicy();
            policy.setAssistantProviderId(row.getProviderId());
            policy.setAssistantModel(row.getModel());
            policyRepository.save(policy);
        }
        return usageView(u);
    }

    private LlmProvider requireProvider(String id, String label) {
        return providerRepository.findById(id).orElseThrow(() -> new IllegalArgumentException(label + "不存在"));
    }

    /** 模型要在通道的模型列表里；图片识别还要标记了「支持图片输入」 */
    private String checkModel(LlmProvider p, String model, String usage) {
        List<String> models = parseModels(p);
        if (model != null && !models.isEmpty() && models.stream().noneMatch(m -> m.equalsIgnoreCase(model))) {
            throw new IllegalArgumentException("模型「" + model + "」不在通道「" + p.getName() + "」的模型列表中");
        }
        if (USAGE_VISION.equals(usage) && !supportsVision(p, model)) {
            throw new IllegalArgumentException("通道「" + p.getName() + "」的模型「"
                    + (model == null ? p.getDefaultModel() : model) + "」还不是图片理解模型，请先在「图片理解」页添加");
        }
        if (USAGE_VISION.equals(usage)) {
            String m = model == null ? p.getDefaultModel() : model;
            Map<String, Object> probe = m == null ? null : visionProbes(p).get(m.toLowerCase(Locale.ROOT));
            if (probe == null || !"SUCCESS".equals(probe.get("status"))) {
                throw new IllegalArgumentException("「" + m + "」的看图测试还没通过，通过后才能设为默认或备用");
            }
        }
        return model;
    }

    /** 接口地址是不是本机或内网（用来告诉用户后台任务是否发往云端） */
    public static boolean isLocalEndpoint(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return false;
        }
        String host;
        try {
            host = java.net.URI.create(baseUrl.strip()).getHost();
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(Locale.ROOT);
        if (host.equals("localhost") || host.endsWith(".local") || host.equals("::1") || host.equals("[::1]")) {
            return true;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d+)\\.(\\d+)\\.\\d+\\.\\d+$").matcher(host);
        if (!m.matches()) {
            return false;
        }
        int a = Integer.parseInt(m.group(1));
        int b = Integer.parseInt(m.group(2));
        return a == 127 || a == 10 || (a == 192 && b == 168) || (a == 172 && b >= 16 && b <= 31) || (a == 169 && b == 254);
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
