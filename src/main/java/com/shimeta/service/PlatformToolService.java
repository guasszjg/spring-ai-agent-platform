package com.shimeta.service;

import com.shimeta.config.OutboundUrlValidator;
import com.shimeta.config.SecretCrypto;
import com.shimeta.model.PageResult;
import com.shimeta.model.PlatformTool;
import com.shimeta.model.PlatformToolUpdateRequest;
import com.shimeta.model.PlatformToolView;
import com.shimeta.repository.PlatformToolRepository;
import com.shimeta.tool.AgentToolRegistry;
import com.shimeta.tool.HttpToolSpec;
import com.shimeta.tool.PlatformToolCatalog;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class PlatformToolService {

    public static final String BOCHA_TOOL_ID = "tool-bocha-web-search";
    public static final String BOCHA_TOOL_CODE = "bocha_web_search";
    public static final String DEEPSEEK_SEARCH_TOOL_ID = "tool-deepseek-web-search";
    public static final String DEEPSEEK_SEARCH_TOOL_CODE = "deepseek_web_search";

    /** 取 DeepSeek 通道 Key 用；setter 注入避免与网关服务形成构造循环 */
    private LlmGatewayService gatewayService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setGatewayService(LlmGatewayService gatewayService) {
        this.gatewayService = gatewayService;
    }

    private final PlatformToolRepository repository;
    private final SecretCrypto secretCrypto;
    private final ObjectMapper objectMapper;
    private final AgentToolRegistry toolRegistry;
    private final OutboundUrlValidator urlValidator;

    @PersistenceContext
    private EntityManager entityManager;

    public PlatformToolService(PlatformToolRepository repository,
                               SecretCrypto secretCrypto,
                               ObjectMapper objectMapper,
                               AgentToolRegistry toolRegistry,
                               OutboundUrlValidator urlValidator) {
        this.repository = repository;
        this.secretCrypto = secretCrypto;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.toolRegistry = toolRegistry;
        this.urlValidator = urlValidator;
    }

    @Transactional
    public List<PlatformToolView> list() {
        seedMissingBuiltins();
        List<PlatformToolView> views = repository.findAllByOrderBySortOrderAsc().stream()
                .map(this::toView)
                .collect(Collectors.toList());
        if (!views.isEmpty()) {
            return views;
        }
        return PlatformToolCatalog.builtins().stream()
                .map(this::toView)
                .collect(Collectors.toList());
    }

    /** 只读查询平台工具列表（不触发写事务与 flush，供 AI 助手等只读查询路径使用）。 */
    @Transactional(readOnly = true)
    public List<PlatformToolView> listReadOnly() {
        List<PlatformToolView> views = repository.findAllByOrderBySortOrderAsc().stream()
                .map(this::toView)
                .collect(Collectors.toList());
        if (!views.isEmpty()) {
            return views;
        }
        return PlatformToolCatalog.builtins().stream()
                .map(this::toView)
                .collect(Collectors.toList());
    }

    /** 工具开关只需要标识与状态，读取时不解密任何工具凭证。 */
    @Transactional(readOnly = true)
    public List<PlatformToolView> listAgentToolOptions() {
        List<PlatformTool> tools = new ArrayList<>(repository.findAllByOrderBySortOrderAsc());
        for (PlatformTool builtin : PlatformToolCatalog.builtins()) {
            if (tools.stream().noneMatch(tool -> builtin.getId().equals(tool.getId())
                    || builtin.getCode().equals(tool.getCode()))) {
                tools.add(builtin);
            }
        }
        return tools.stream().map(tool -> {
            PlatformToolView view = new PlatformToolView();
            view.setId(tool.getId());
            view.setCode(tool.getCode());
            view.setName(tool.getName());
            view.setTitle(tool.getTitle());
            view.setPrefix(tool.getPrefix());
            view.setCategory(tool.getCategory());
            view.setEnabled(tool.getEnabled());
            return view;
        }).toList();
    }

    @Transactional
    public PageResult<PlatformToolView> page(String keyword, String category, int page, int size) {
        List<PlatformToolView> all = list();
        String q = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        String cat = category == null || category.isBlank() || "ALL".equalsIgnoreCase(category) ? "" : category.trim();
        List<PlatformToolView> filtered = all.stream()
                .filter(item -> cat.isEmpty() || cat.equalsIgnoreCase(item.getCategory()))
                .filter(item -> q.isEmpty() || matches(item, q))
                .collect(Collectors.toList());
        int safeSize = size <= 0 ? 6 : Math.min(size, 50);
        int safePage = Math.max(page, 1);
        int from = Math.min((safePage - 1) * safeSize, filtered.size());
        int to = Math.min(from + safeSize, filtered.size());
        return new PageResult<>(new ArrayList<>(filtered.subList(from, to)), filtered.size(), safePage, safeSize);
    }

    @Transactional
    public PlatformToolView create(PlatformToolUpdateRequest req) {
        if (req.getName() == null || req.getName().isBlank()) {
            throw new IllegalArgumentException("工具名称不能为空");
        }
        if (req.getDescription() == null || req.getDescription().isBlank()) {
            throw new IllegalArgumentException("请填写工具提示词，告诉模型何时调用");
        }
        Map<String, Object> config = req.getConfig() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(req.getConfig());
        String url = stringVal(config.get("url"));
        if (url.isBlank()) {
            throw new IllegalArgumentException("自定义工具必须填写 HTTP 接口地址");
        }
        urlValidator.validateProviderBaseUrl(url);
        String method = stringVal(config.get("method"));
        if (method.isBlank()) {
            method = "POST";
        }
        config.put("url", url.trim());
        config.put("method", method.toUpperCase(Locale.ROOT));
        if (!config.containsKey("timeoutSeconds")) {
            config.put("timeoutSeconds", 8);
        }

        String name = req.getName().trim();
        String title = req.getTitle() == null || req.getTitle().isBlank() ? name : req.getTitle().trim();
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        PlatformTool entity = new PlatformTool();
        entity.setId("tool-http-" + suffix);
        if (req.getUnitPrice() != null) {
            entity.setUnitPrice(validUnitPrice(req.getUnitPrice()));
        }
        entity.setCode("http_" + suffix);
        entity.setName(name);
        entity.setTitle(title);
        entity.setPrefix("http");
        entity.setCategory("CUSTOM");
        entity.setIcon("fa-solid fa-plug");
        entity.setIconClass("icon-orange");
        entity.setHelp(req.getHelp() == null || req.getHelp().isBlank() ? "用户自定义 HTTP 工具" : req.getHelp().trim());
        entity.setDescription(req.getDescription().trim());
        entity.setConfigJson(writeConfig(config));
        entity.setEnabled(req.getEnabled() == null || req.getEnabled());
        entity.setBuiltin(false);
        entity.setSortOrder(200);
        if (req.getApiKey() != null && !req.getApiKey().isBlank()) {
            entity.setApiKeyEncrypted(secretCrypto.encrypt(req.getApiKey().trim()));
        }
        return toView(repository.save(entity));
    }

    @Transactional
    public void delete(String id) {
        PlatformTool entity = require(id);
        if (Boolean.TRUE.equals(entity.getBuiltin())) {
            throw new IllegalArgumentException("内置工具不能删除，只能停用或修改默认参数");
        }
        repository.deleteById(id);
    }

    public List<HttpToolSpec> httpRuntimeSpecs() {
        List<HttpToolSpec> specs = new ArrayList<>();
        for (PlatformTool entity : repository.findAll()) {
            if (!isHttp(entity) || !Boolean.TRUE.equals(entity.getEnabled())) {
                continue;
            }
            Map<String, Object> config = readConfig(entity.getConfigJson());
            HttpToolSpec spec = new HttpToolSpec();
            spec.setCode(entity.getCode());
            spec.setName(entity.getName());
            spec.setDescription(entity.getDescription());
            spec.setMethod(stringVal(config.get("method")));
            spec.setUrl(stringVal(config.get("url")));
            spec.setApiKey(decrypt(entity));
            spec.setTimeoutSeconds(intVal(config.get("timeoutSeconds"), 8));
            specs.add(spec);
        }
        return specs;
    }

    public Map<String, Map<String, Object>> runtimeConfigs() {
        LinkedHashMap<String, Map<String, Object>> configs = new LinkedHashMap<>();
        for (PlatformTool entity : repository.findAll()) {
            if (entity.getCode() == null || entity.getCode().isBlank()) {
                continue;
            }
            configs.put(entity.getCode(), readConfig(entity.getConfigJson()));
        }
        return configs;
    }

    /** 在「工具管理」中被停用的平台工具编码集合（小写），对话运行时强制过滤，已配置过的智能体也不会再调用。 */
    public java.util.Set<String> disabledToolCodes() {
        java.util.Set<String> disabled = new java.util.HashSet<>();
        for (PlatformTool entity : repository.findAll()) {
            if (entity.getCode() != null && !entity.getCode().isBlank() && !Boolean.TRUE.equals(entity.getEnabled())) {
                disabled.add(entity.getCode().trim().toLowerCase(Locale.ROOT));
            }
        }
        return disabled;
    }

    private void seedMissingBuiltins() {
        List<PlatformTool> missing = PlatformToolCatalog.builtins().stream()
                .filter(this::isMissingBuiltin)
                .toList();
        if (missing.isEmpty()) {
            return;
        }
        if (entityManager != null) {
            // The first parallel requests can both see an empty catalog before either transaction commits.
            entityManager.createNativeQuery("select 1 from pg_advisory_xact_lock(2129871303, 1)").getSingleResult();
        }
        for (PlatformTool builtin : missing) {
            if (isMissingBuiltin(builtin)) {
                repository.save(builtin);
            }
        }
        if (entityManager != null) {
            entityManager.flush();
        }
    }

    private boolean isMissingBuiltin(PlatformTool tool) {
        return !repository.existsById(tool.getId()) && repository.findByCode(tool.getCode()).isEmpty();
    }

    @Transactional(readOnly = true)
    public PlatformToolView get(String id) {
        return toView(require(id));
    }

    @Transactional
    public PlatformToolView update(String id, PlatformToolUpdateRequest req) {
        PlatformTool entity = require(id);
        if (req.getUnitPrice() != null) {
            entity.setUnitPrice(validUnitPrice(req.getUnitPrice()));
        }
        if (req.getTitle() != null && !req.getTitle().isBlank()) {
            entity.setTitle(req.getTitle().trim());
        }
        if (req.getHelp() != null) {
            entity.setHelp(req.getHelp().trim());
        }
        if (req.getDescription() != null && !req.getDescription().isBlank()) {
            entity.setDescription(req.getDescription().trim());
        }
        if (req.getEnabled() != null) {
            entity.setEnabled(req.getEnabled());
        }
        if (req.getName() != null && !req.getName().isBlank() && !Boolean.TRUE.equals(entity.getBuiltin())) {
            entity.setName(req.getName().trim());
        }
        if (req.getConfig() != null) {
            Map<String, Object> config = new LinkedHashMap<>(req.getConfig());
            if (isHttp(entity)) {
                String url = stringVal(config.get("url"));
                if (url.isBlank()) {
                    throw new IllegalArgumentException("自定义工具必须填写 HTTP 接口地址");
                }
                urlValidator.validateProviderBaseUrl(url);
                config.put("url", url.trim());
                String method = stringVal(config.get("method"));
                config.put("method", method.isBlank() ? "POST" : method.toUpperCase(Locale.ROOT));
            }
            entity.setConfigJson(writeConfig(config));
        }
        if (req.getApiKey() != null && !req.getApiKey().isBlank()) {
            if (!isBocha(entity) && !isHttp(entity) && !isDeepSeekSearch(entity)) {
                throw new IllegalArgumentException("当前工具不支持配置 API Key");
            }
            entity.setApiKeyEncrypted(secretCrypto.encrypt(req.getApiKey().trim()));
        }
        return toView(repository.save(entity));
    }

    @Transactional
    public PlatformToolView setEnabled(String id, boolean enabled) {
        PlatformTool entity = require(id);
        entity.setEnabled(enabled);
        return toView(repository.save(entity));
    }

    @Transactional(readOnly = true)
    public String getBochaApiKey() {
        return repository.findById(BOCHA_TOOL_ID)
                .or(() -> repository.findByCode(BOCHA_TOOL_CODE))
                .map(PlatformTool::getApiKeyEncrypted)
                .filter(value -> value != null && !value.isBlank())
                .map(secretCrypto::decrypt)
                .orElse(null);
    }

    /**
     * DeepSeek 联网搜索使用的 Key：工具管理页单独填写的优先，否则用模型网关里 DeepSeek 通道的 Key。
     */
    public String resolveDeepSeekSearchKey() {
        String own = repository.findById(DEEPSEEK_SEARCH_TOOL_ID)
                .or(() -> repository.findByCode(DEEPSEEK_SEARCH_TOOL_CODE))
                .map(PlatformTool::getApiKeyEncrypted)
                .filter(value -> value != null && !value.isBlank())
                .map(secretCrypto::decrypt)
                .orElse(null);
        return own != null && !own.isBlank() ? own : gatewayDeepSeekKey();
    }

    private String gatewayDeepSeekKey() {
        return gatewayService != null ? gatewayService.deepSeekApiKey() : null;
    }

    private boolean isDeepSeekSearch(PlatformTool entity) {
        return entity != null && (DEEPSEEK_SEARCH_TOOL_ID.equals(entity.getId()) || DEEPSEEK_SEARCH_TOOL_CODE.equals(entity.getCode()));
    }

    public Map<String, Object> testConnection(String id, String draftApiKey) {
        return testConnection(id, draftApiKey, null);
    }

    public Map<String, Object> testConnection(String id, String draftApiKey, String source) {
        PlatformTool entity = require(id);
        if ("hot_list".equals(entity.getCode())) {
            return toolRegistry.testHotList();
        }
        // 旧客户端不指定来源时保持原优先级。显式选择时不得悄悄改用其他凭证。
        String key;
        if (source == null || source.isBlank()) {
            key = draftApiKey != null && !draftApiKey.isBlank() ? draftApiKey.trim() : decrypt(entity);
        } else if ("SYSTEM".equals(source) && isBocha(entity)) {
            return toolRegistry.testSystemBochaConnection();
        } else {
            key = switch (source) {
                case "DRAFT" -> draftApiKey == null ? null : draftApiKey.trim();
                case "SAVED" -> decrypt(entity);
                case "GATEWAY" -> {
                    if (!isDeepSeekSearch(entity)) throw new IllegalArgumentException("仅 DeepSeek 搜索可测试网关 Key");
                    yield gatewayDeepSeekKey();
                }
                case "NONE" -> {
                    if (!isHttp(entity) || isBocha(entity) || isDeepSeekSearch(entity)) {
                        throw new IllegalArgumentException("该工具不支持无 Key 测试");
                    }
                    yield null;
                }
                default -> throw new IllegalArgumentException("不支持的测试凭证来源");
            };
            if (!"NONE".equals(source) && (key == null || key.isBlank())) {
                throw new IllegalArgumentException("所选来源没有可用的 Key，请检查配置");
            }
        }
        if (isBocha(entity)) {
            return toolRegistry.testBochaConnection(key);
        }
        if (isDeepSeekSearch(entity)) {
            return toolRegistry.testDeepSeekSearch(key != null && !key.isBlank() ? key : gatewayDeepSeekKey());
        }
        if (isHttp(entity)) {
            Map<String, Object> config = readConfig(entity.getConfigJson());
            HttpToolSpec spec = new HttpToolSpec();
            spec.setCode(entity.getCode());
            spec.setName(entity.getName());
            spec.setMethod(stringVal(config.get("method")));
            spec.setUrl(stringVal(config.get("url")));
            spec.setApiKey(key);
            spec.setTimeoutSeconds(intVal(config.get("timeoutSeconds"), 8));
            return toolRegistry.testHttpTool(spec);
        }
        throw new IllegalArgumentException("当前工具无需连通性测试");
    }

    private static java.math.BigDecimal validUnitPrice(java.math.BigDecimal price) {
        if (price.signum() < 0 || price.compareTo(new java.math.BigDecimal("1000")) > 0) {
            throw new IllegalArgumentException("单价需在 0～1000 元/次之间");
        }
        return price.setScale(4, java.math.RoundingMode.HALF_UP);
    }

    private PlatformTool require(String id) {
        return repository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("未找到平台工具: " + id));
    }

    private boolean isHttp(PlatformTool entity) {
        if (entity == null) {
            return false;
        }
        if ("CUSTOM".equalsIgnoreCase(entity.getCategory()) || "http".equalsIgnoreCase(entity.getPrefix())) {
            return true;
        }
        return !Boolean.TRUE.equals(entity.getBuiltin()) && stringVal(readConfig(entity.getConfigJson()).get("url")).length() > 0;
    }

    private boolean matches(PlatformToolView item, String q) {
        return contains(item.getName(), q) || contains(item.getTitle(), q) || contains(item.getPrefix(), q)
                || contains(item.getCode(), q) || contains(item.getHelp(), q) || contains(item.getDescription(), q);
    }

    private boolean contains(String value, String q) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(q);
    }

    private String stringVal(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private int intVal(Object value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(String.valueOf(value));
        } catch (Exception e) {
            return fallback;
        }
    }

    private boolean isBocha(PlatformTool entity) {
        return BOCHA_TOOL_ID.equals(entity.getId())
                || BOCHA_TOOL_CODE.equals(entity.getCode())
                || "bocha".equalsIgnoreCase(entity.getPrefix())
                || "bocha".equalsIgnoreCase(entity.getCustomIcon());
    }

    private PlatformToolView toView(PlatformTool entity) {
        PlatformToolView view = new PlatformToolView();
        view.setId(entity.getId());
        view.setCode(entity.getCode());
        view.setName(entity.getName());
        view.setTitle(entity.getTitle());
        view.setPrefix(entity.getPrefix());
        view.setCategory(entity.getCategory());
        view.setIcon(entity.getIcon());
        view.setIconClass(entity.getIconClass());
        view.setCustomIcon(entity.getCustomIcon());
        view.setHelp(entity.getHelp());
        view.setDescription(entity.getDescription());
        view.setConfig(readConfig(entity.getConfigJson()));
        view.setEnabled(Boolean.TRUE.equals(entity.getEnabled()));
        view.setBuiltin(Boolean.TRUE.equals(entity.getBuiltin()));
        view.setSortOrder(entity.getSortOrder());
        view.setUnitPrice(entity.getUnitPrice());
        view.setUpdatedAt(entity.getUpdatedAt());
        String plain = decrypt(entity);
        boolean hasKey = plain != null && !plain.isBlank();
        view.setHasApiKey(hasKey);
        if (isDeepSeekSearch(entity)) {
            String gatewayKey = gatewayDeepSeekKey();
            view.setHasFallbackKey(gatewayKey != null && !gatewayKey.isBlank());
        } else if (isBocha(entity)) {
            view.setHasFallbackKey(toolRegistry.hasSystemBochaKey());
        }
        if (hasKey) {
            if (plain.length() <= 8) {
                view.setApiKeyMasked("****");
            } else {
                view.setApiKeyMasked(plain.substring(0, 3) + "..." + plain.substring(plain.length() - 4));
            }
        } else {
            view.setApiKeyMasked("");
        }
        return view;
    }

    private String decrypt(PlatformTool entity) {
        String encrypted = entity.getApiKeyEncrypted();
        if (encrypted == null || encrypted.isBlank()) {
            return null;
        }
        return secretCrypto.decrypt(encrypted);
    }

    private Map<String, Object> readConfig(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private String writeConfig(Map<String, Object> config) {
        try {
            return objectMapper.writeValueAsString(config);
        } catch (Exception e) {
            throw new IllegalArgumentException("工具参数无法序列化");
        }
    }
}
