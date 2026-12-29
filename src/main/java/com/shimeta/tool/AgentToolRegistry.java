package com.shimeta.tool;

import com.shimeta.config.OutboundUrlValidator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
public class AgentToolRegistry {

    private static final Logger log = LoggerFactory.getLogger(AgentToolRegistry.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .build();

    private final ThreadLocal<String> currentContextBochaApiKey = new ThreadLocal<>();
    private final ThreadLocal<String> currentContextDeepSeekKey = new ThreadLocal<>();
    private final ThreadLocal<String> currentContextAgentId = new ThreadLocal<>();
    /** 工具调用统计；setter 注入，单元测试里可以不提供 */
    private com.shimeta.service.ToolUsageService usageService;

    /** 工具别名 → 统计用的工具编码（与工具管理页的编码一致） */
    private static final Map<String, String> TOOL_ALIASES = Map.of(
            "get_current_time", "time_get_current_time",
            "calculate_weekday", "time_calculate_weekday",
            "convert_timezone", "time_convert_timezone",
            "timestamp_converter", "time_timestamp_converter",
            "date_calculator", "time_date_calculator",
            "web_search", "bocha_web_search");
    /** 工具返回这些前缀时记为调用失败 */
    private static final List<String> FAILURE_PREFIXES = List.of(
            "工具执行失败", "未知工具", "【联网检索异常】", "【联网检索提示】", "【联网检索插件】", "【自定义工具失败】",
            com.shimeta.mcp.McpToolInvoker.FAILURE_PREFIX);
    /** DeepSeek 搜索接口地址；包内可见便于测试替换 */
    String deepSeekSearchUrl = "https://api.deepseek.com/v1/tools/search";
    private final ThreadLocal<Map<String, Map<String, Object>>> currentPlatformConfigs = new ThreadLocal<>();
    private final ThreadLocal<java.util.Set<String>> currentDisabledPlatformTools = new ThreadLocal<>();
    private final ThreadLocal<List<HttpToolSpec>> currentHttpTools = new ThreadLocal<>();
    private final ThreadLocal<List<com.shimeta.mcp.McpToolSpec>> currentMcpTools = new ThreadLocal<>();
    private com.shimeta.mcp.McpToolInvoker mcpInvoker;
    private final String configuredBochaApiKey;
    private final OutboundUrlValidator urlValidator;

    public AgentToolRegistry(@Value("${app.bocha.api-key:}") String configuredBochaApiKey,
                             OutboundUrlValidator urlValidator) {
        this.configuredBochaApiKey = configuredBochaApiKey == null ? "" : configuredBochaApiKey.trim();
        this.urlValidator = urlValidator;
    }

    public void setCurrentContextBochaApiKey(String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            currentContextBochaApiKey.set(apiKey.trim());
        } else {
            currentContextBochaApiKey.remove();
        }
    }

    /** 本次对话 DeepSeek 联网搜索使用的 Key（来自工具管理页或模型网关的 DeepSeek 通道） */
    public void setCurrentContextDeepSeekKey(String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            currentContextDeepSeekKey.set(apiKey.trim());
        } else {
            currentContextDeepSeekKey.remove();
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUsageService(com.shimeta.service.ToolUsageService usageService) {
        this.usageService = usageService;
    }

    /** 本次对话所属的智能体，用于工具调用统计按智能体拆分 */
    public void setCurrentContextAgentId(String agentId) {
        if (agentId != null && !agentId.isBlank()) {
            currentContextAgentId.set(agentId);
        } else {
            currentContextAgentId.remove();
        }
    }

    public void setPlatformConfigs(Map<String, Map<String, Object>> configs) {
        if (configs == null || configs.isEmpty()) {
            currentPlatformConfigs.remove();
        } else {
            currentPlatformConfigs.set(configs);
        }
    }

    /** 在平台「工具管理」中停用的工具编码集合：不向模型下发定义且拒绝执行。 */
    public void setDisabledPlatformTools(java.util.Set<String> disabledCodes) {
        if (disabledCodes == null || disabledCodes.isEmpty()) {
            currentDisabledPlatformTools.remove();
        } else {
            java.util.Set<String> normalized = new java.util.HashSet<>();
            for (String code : disabledCodes) {
                if (code != null && !code.isBlank()) {
                    normalized.add(code.trim().toLowerCase(java.util.Locale.ROOT));
                }
            }
            if (normalized.isEmpty()) {
                currentDisabledPlatformTools.remove();
            } else {
                currentDisabledPlatformTools.set(normalized);
            }
        }
    }

    private boolean isPlatformToolDisabled(String toolName) {
        java.util.Set<String> disabled = currentDisabledPlatformTools.get();
        if (disabled == null || disabled.isEmpty() || toolName == null || toolName.isBlank()) {
            return false;
        }
        String canonical = TOOL_ALIASES.getOrDefault(toolName, toolName).toLowerCase(java.util.Locale.ROOT);
        return disabled.contains(canonical) || disabled.contains(toolName.toLowerCase(java.util.Locale.ROOT));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMcpInvoker(com.shimeta.mcp.McpToolInvoker mcpInvoker) {
        this.mcpInvoker = mcpInvoker;
    }

    /** 本次对话可用的 MCP 工具（已审核启用的全部）；是否发给模型还要看智能体有没有勾选 */
    public void setMcpTools(List<com.shimeta.mcp.McpToolSpec> specs) {
        if (specs == null || specs.isEmpty()) {
            currentMcpTools.remove();
        } else {
            currentMcpTools.set(specs);
        }
    }

    private final ThreadLocal<com.shimeta.skill.SkillSession> currentSkills = new ThreadLocal<>();
    private final ThreadLocal<com.shimeta.service.KnowledgeSearchSession> currentKnowledge = new ThreadLocal<>();

    /** 本次对话「模型自主检索」的知识库；search_knowledge 调用由它处理 */
    public void setKnowledgeSession(com.shimeta.service.KnowledgeSearchSession session) {
        if (session == null || session.isEmpty()) {
            currentKnowledge.remove();
        } else {
            currentKnowledge.set(session);
        }
    }

    public com.shimeta.service.KnowledgeSearchSession currentKnowledgeSession() {
        return currentKnowledge.get();
    }

    /** 本次对话的技能；load_skill 调用由它处理 */
    public void setSkillSession(com.shimeta.skill.SkillSession session) {
        if (session == null || session.isEmpty()) {
            currentSkills.remove();
        } else {
            currentSkills.set(session);
        }
    }

    public com.shimeta.skill.SkillSession currentSkillSession() {
        return currentSkills.get();
    }

    public void setHttpTools(List<HttpToolSpec> specs) {
        if (specs == null || specs.isEmpty()) {
            currentHttpTools.remove();
        } else {
            currentHttpTools.set(specs);
        }
    }

    /**
     * 本轮实际发给模型的函数名（执行白名单）。为 null 时不限制（平台管理 AI 助手等不走这里的调用方）。
     * 模型请求了没下发、已停用或越权的函数时不执行，返回说明。
     */
    private final ThreadLocal<java.util.Set<String>> currentAllowed = new ThreadLocal<>();
    /** 本轮实际执行过的函数名（用于「先有结果才可用」的工具） */
    private final ThreadLocal<java.util.Set<String>> currentCalled = new ThreadLocal<>();

    public void setAllowedFunctions(java.util.Collection<String> names) {
        if (names == null) {
            currentAllowed.remove();
        } else {
            currentAllowed.set(java.util.Set.copyOf(names));
        }
    }

    public java.util.Set<String> calledFunctions() {
        java.util.Set<String> s = currentCalled.get();
        return s == null ? java.util.Set.of() : java.util.Set.copyOf(s);
    }

    public void clearCurrentContext() {
        com.shimeta.service.tool.ToolTurnState.clear();
        currentAllowed.remove();
        currentCalled.remove();
        currentWebSearchQuota.remove();
        currentContextBochaApiKey.remove();
        currentContextDeepSeekKey.remove();
        currentContextAgentId.remove();
        currentPlatformConfigs.remove();
        currentDisabledPlatformTools.remove();
        currentHttpTools.remove();
        currentMcpTools.remove();
        currentSkills.remove();
        currentKnowledge.remove();
        ToolParamTurn.clear();
    }

    public List<Map<String, Object>> getToolDefinitions(List<String> enabledToolNames) {
        List<Map<String, Object>> list = new ArrayList<>();

        addIfEnabled(list, enabledToolNames, "获取当前时间", "time_get_current_time",
                "获取当前系统的精确日期和时间（包含年月日、当前多少号、时分秒以及星期几）。当用户询问“今天多少号”、“今天几号”、“现在几点”、“当前时间”、“今天日期”等任何当前时钟与日期问题时必须调用本工具。",
                Map.of("type", "object",
                        "properties", Map.of(
                                "timezone", Map.of(
                                        "type", "string",
                                        "description", "目标时区ID，默认 Asia/Shanghai (北京时间)。若用户未特别指定其他城市时区，请直接填 Asia/Shanghai",
                                        "default", "Asia/Shanghai"
                                )
                        )
                ));

        addIfEnabled(list, enabledToolNames, "星期几计算器", "time_calculate_weekday",
                "计算历史上或未来的某个具体日期是星期几。当用户询问某一天（例如2028-08-08、明天、下周五等转换为YYYY-MM-DD后）是周几或星期几时调用。",
                Map.of("type", "object",
                        "properties", Map.of(
                                "date", Map.of(
                                        "type", "string",
                                        "description", "目标具体日期，格式为 YYYY-MM-DD，例如 2028-08-08"
                                )
                        ),
                        "required", List.of("date")
                ));

        addIfEnabled(list, enabledToolNames, "时区转换", "time_convert_timezone",
                "将指定时间在不同时区之间进行换算转换。例如将北京时间转换为纽约时间、东京时间或伦敦时间。",
                Map.of("type", "object",
                        "properties", Map.of(
                                "datetime", Map.of(
                                        "type", "string",
                                        "description", "源时间字符串，格式 yyyy-MM-dd HH:mm:ss"
                                ),
                                "from_timezone", Map.of(
                                        "type", "string",
                                        "description", "源时区，默认 Asia/Shanghai"
                                ),
                                "to_timezone", Map.of(
                                        "type", "string",
                                        "description", "目标时区，如 America/New_York, Europe/London, Asia/Tokyo"
                                )
                        ),
                        "required", List.of("datetime", "to_timezone")
                ));

        addIfEnabled(list, enabledToolNames, "时间戳转换", "time_timestamp_converter",
                "Unix时间戳与格式化时间字符串之间的相互转换。可将秒级/毫秒级时间戳转为日期时间，或将日期时间转为时间戳。",
                Map.of("type", "object",
                        "properties", Map.of(
                                "timestamp", Map.of(
                                        "type", "number",
                                        "description", "秒级(10位)或毫秒级(13位)Unix时间戳，将其转为日期时间字符串"
                                ),
                                "datetime", Map.of(
                                        "type", "string",
                                        "description", "格式化日期时间字符串（yyyy-MM-dd HH:mm:ss），将其转为Unix时间戳"
                                )
                        )
                ));

        addIfEnabled(list, enabledToolNames, "获取时间戳", "time_date_calculator",
                "计算两个日期之间相隔的天数，或者计算基准日期增加/减少若干天后的新日期。",
                Map.of("type", "object",
                        "properties", Map.of(
                                "base_date", Map.of(
                                        "type", "string",
                                        "description", "基准日期，格式 yyyy-MM-dd，留空则默认为今天"
                                ),
                                "days_offset", Map.of(
                                        "type", "integer",
                                        "description", "偏移天数，正数表示往后推算，负数表示往前推算（例如 10 表示 10 天后，-5 表示 5 天前）"
                                ),
                                "target_date", Map.of(
                                        "type", "string",
                                        "description", "目标日期，格式 yyyy-MM-dd。若提供则计算 base_date 与 target_date 之间相隔天数"
                                )
                        )
                ));

        addIfEnabled(list, enabledToolNames, "联网检索", "bocha_web_search",
                "博查 AI 联网搜索引擎。当用户询问最新时事、实时天气、新闻事件、实时数据或任何需要获取最新互联网真实信息的场景时，必须调用本工具检索权威事实。注意：严禁用本工具查询“今天几号”、“现在几点”等系统时钟问题（当前日期时间请直接使用系统基准时间或获取当前时间工具）。",
                Map.of("type", "object",
                        "properties", Map.of(
                                "query", Map.of(
                                        "type", "string",
                                        "description", "搜索关键词或查询短句，例如：深圳明天天气预报、最新国际新闻等"
                                )
                        ),
                        "required", List.of("query")
                ));

        if (enabledToolNames != null && enabledToolNames.stream().anyMatch(t ->
                HotListTool.CODE.equalsIgnoreCase(t) || HotListTool.NAME.equals(t))) {
            addIfEnabled(list, enabledToolNames, HotListTool.NAME, HotListTool.CODE, HotListTool.DESCRIPTION, HotListTool.schema());
        }

        addIfEnabled(list, enabledToolNames, "DeepSeek 联网搜索", "deepseek_web_search",
                "DeepSeek 联网搜索引擎。当用户询问最新时事、实时天气、新闻事件、实时数据或任何需要获取最新互联网真实信息的场景时，必须调用本工具检索权威事实。注意：严禁用本工具查询“今天几号”、“现在几点”等系统时钟问题（当前日期时间请直接使用系统基准时间或获取当前时间工具）。",
                Map.of("type", "object",
                        "properties", Map.of(
                                "query", Map.of(
                                        "type", "string",
                                        "description", "搜索关键词，128 字以内，例如：深圳明天天气预报。支持 site:、after:2026-01-01 等搜索语法"
                                )
                        ),
                        "required", List.of("query")
                ));

        List<HttpToolSpec> httpTools = currentHttpTools.get();
        if (httpTools != null) {
            for (HttpToolSpec spec : httpTools) {
                if (spec.getCode() == null || spec.getName() == null) {
                    continue;
                }
                addIfEnabled(list, enabledToolNames, spec.getName(), spec.getCode(),
                        spec.getDescription() != null ? spec.getDescription() : spec.getName(),
                        Map.of("type", "object",
                                "properties", Map.of(
                                        "query", Map.of(
                                                "type", "string",
                                                "description", "调用该自定义工具时需要传入的查询内容或业务参数"
                                        )
                                ),
                                "required", List.of("query")
                        ));
            }
        }

        // MCP 工具只在智能体明确勾选时才发给模型，按函数名精确匹配（内置工具在从没保存过工具配置时会全部带上，MCP 不跟这个规则）
        List<com.shimeta.mcp.McpToolSpec> mcpTools = currentMcpTools.get();
        if (mcpTools != null && enabledToolNames != null) {
            for (com.shimeta.mcp.McpToolSpec spec : mcpTools) {
                if (enabledToolNames.stream().noneMatch(name -> name.equalsIgnoreCase(spec.functionName()))) {
                    continue;
                }
                String description = spec.description() != null && !spec.description().isBlank()
                        ? spec.description() : (spec.title() != null ? spec.title() : spec.toolName());
                Map<String, Object> fn = new LinkedHashMap<>();
                fn.put("name", spec.functionName());
                fn.put("description", description.length() > 1024 ? description.substring(0, 1024) : description);
                if (!com.shimeta.mcp.NavigationTurn.permitted(spec.toolName(),
                        ToolParamTurn.isBound(spec.functionName(), "device_id"))) continue;
                // 绑定到变量的参数由平台填写，不让模型看到
                fn.put("parameters", ToolParamTurn.hide(spec.functionName(),
                        com.shimeta.mcp.NavigationTurn.parameters(spec)));
                Map<String, Object> tool = new LinkedHashMap<>();
                tool.put("type", "function");
                tool.put("function", fn);
                list.add(tool);
            }
        }

        return list;
    }

    private com.shimeta.mcp.McpToolSpec findMcpTool(String toolName) {
        List<com.shimeta.mcp.McpToolSpec> specs = currentMcpTools.get();
        if (specs == null || toolName == null) {
            return null;
        }
        return specs.stream().filter(spec -> toolName.equals(spec.functionName())).findFirst().orElse(null);
    }

    private void addIfEnabled(List<Map<String, Object>> list, List<String> enabledToolNames,
                              String uiName, String functionName, String description, Map<String, Object> parameters) {
        if (isPlatformToolDisabled(functionName)) {
            return;
        }
        // null 表示智能体从没保存过工具配置（老数据），沿用默认带上全部内置工具；空列表表示用户明确不要任何工具
        if (enabledToolNames != null) {
            boolean matched = enabledToolNames.stream().anyMatch(name ->
                    name.equalsIgnoreCase(uiName)
                            || name.equalsIgnoreCase(functionName)
                            || uiName.contains(name)
                            || name.contains(uiName));
            if (!matched) {
                return;
            }
        }

        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("type", "function");
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", functionName);
        fn.put("description", description);
        fn.put("parameters", parameters);
        tool.put("function", fn);
        list.add(tool);
    }

    public String execute(String toolName, String argumentsJson) {
        java.util.Set<String> allowed = currentAllowed.get();
        if (allowed != null && (toolName == null
                || !allowed.contains(toolName) && !com.shimeta.service.tool.ToolTurnState.isSupplied(toolName))) {
            // 智能体已启用、本轮按问题没下发的工具：这次不执行，下一轮补发它的说明，让模型按正确参数重新调用
            if (com.shimeta.service.tool.ToolTurnState.requestSupplement(toolName)) {
                log.info("模型请求了本轮没下发的工具 [{}]，下一轮补充提供", toolName);
                return "工具「" + toolName + "」这一轮还没有提供，这次没有执行。平台已补充它的说明，请按说明重新调用一次。";
            }
            log.warn("模型请求了本轮没有提供的工具 [{}]，已拒绝执行", toolName);
            return "工具「" + toolName + "」本轮没有提供，不能调用。请直接根据已有信息回答，不要假装已经调用过。";
        }
        java.util.Set<String> called = currentCalled.get();
        if (called == null) {
            called = new java.util.LinkedHashSet<>();
            currentCalled.set(called);
        }
        called.add(toolName);
        // 联网搜索次数控制：真正搜索前占用一次，次数用完就不搜索，把提示交给模型照常回答
        WebSearchQuota quota = currentWebSearchQuota.get();
        WebSearchQuota.Grant grant = null;
        if (quota != null && isWebSearchTool(toolName) && !isPlatformToolDisabled(toolName)) {
            grant = quota.acquire();
            if (!grant.allowed()) {
                return grant.deniedMessage();
            }
        }
        long start = System.currentTimeMillis();
        String result = doExecute(toolName, argumentsJson);
        recordUsage(toolName, result, System.currentTimeMillis() - start);
        if (grant != null && !isBillableSearchResult(result)) {
            grant.refund().run();
        }
        return result;
    }

    /** 会产生费用的联网搜索工具（博查、DeepSeek） */
    public static boolean isWebSearchTool(String toolName) {
        return "bocha_web_search".equals(toolName) || "web_search".equals(toolName) || "deepseek_web_search".equals(toolName);
    }

    /** 搜索真的调用了外部接口并拿到了结果才算一次；缺 Key、接口报错、关键词为空、模拟通道都不算 */
    static boolean isBillableSearchResult(String result) {
        return result != null && FAILURE_PREFIXES.stream().noneMatch(result::startsWith)
                && !result.startsWith(MOCK_SEARCH_PREFIX);
    }

    private static final String MOCK_SEARCH_PREFIX = "【联网检索结果 (模拟通道)】";

    private final ThreadLocal<WebSearchQuota> currentWebSearchQuota = new ThreadLocal<>();

    /** 本次对话的联网搜索次数控制；为空表示不限制、不计数 */
    public void setWebSearchQuota(WebSearchQuota quota) {
        if (quota == null) {
            currentWebSearchQuota.remove();
        } else {
            currentWebSearchQuota.set(quota);
        }
    }

    private void recordUsage(String toolName, String result, long latencyMs) {
        if (usageService == null || toolName == null) {
            return;
        }
        String code = TOOL_ALIASES.getOrDefault(toolName, toolName);
        boolean known = HotListTool.CODE.equals(code) || code.startsWith("time_") || com.shimeta.service.KnowledgeSearchSession.TOOL_NAME.equals(code) || "bocha_web_search".equals(code) || "deepseek_web_search".equals(code)
                || findHttpTool(code) != null || findMcpTool(code) != null;
        if (!known) {
            return;
        }
        boolean success = result != null && FAILURE_PREFIXES.stream().noneMatch(result::startsWith);
        usageService.record(code, currentContextAgentId.get(), success, latencyMs);
    }

    private String doExecute(String toolName, String argumentsJson) {
        try {
            JsonNode root = (argumentsJson != null && !argumentsJson.isBlank())
                    ? objectMapper.readTree(argumentsJson)
                    : objectMapper.createObjectNode();

            com.shimeta.skill.SkillSession skills = currentSkills.get();
            if (skills != null && com.shimeta.skill.SkillSession.TOOL_NAME.equals(toolName)) {
                return skills.load(root.path("name").asText(""));
            }
            com.shimeta.service.KnowledgeSearchSession knowledge = currentKnowledge.get();
            if (knowledge != null && com.shimeta.service.KnowledgeSearchSession.TOOL_NAME.equals(toolName)) {
                return knowledge.search(root.path("query").asText(""), root.path("knowledge_base").asText(""));
            }
            com.shimeta.mcp.McpToolSpec mcpTool = findMcpTool(toolName);
            if (mcpTool != null) {
                return mcpInvoker != null ? mcpInvoker.call(mcpTool, argumentsJson)
                        : com.shimeta.mcp.McpToolInvoker.FAILURE_PREFIX + "MCP 功能不可用";
            }
            if (isPlatformToolDisabled(toolName)) {
                return "工具执行失败: 工具 [" + toolName + "] 已在平台工具管理中停用";
            }
            return switch (toolName) {
                case "time_get_current_time", "get_current_time" -> handleGetCurrentTime(root);
                case "time_calculate_weekday", "calculate_weekday" -> handleCalculateWeekday(root);
                case "time_convert_timezone", "convert_timezone" -> handleConvertTimezone(root);
                case "time_timestamp_converter", "timestamp_converter" -> handleTimestampConverter(root);
                case "time_date_calculator", "date_calculator" -> handleDateCalculator(root);
                case "bocha_web_search", "web_search" -> handleBochaWebSearch(root);
                case HotListTool.CODE -> HotListTool.execute(httpClient, objectMapper, root, platformInt(HotListTool.CODE, "count", 5));
                case "deepseek_web_search" -> handleDeepSeekWebSearch(root);
                default -> handleCustomOrUnknown(toolName, root);
            };
        } catch (Exception e) {
            log.error("工具执行异常 [{}]: {}", toolName, e.getMessage(), e);
            return "工具执行失败: " + e.getMessage();
        }
    }

    public String formatToolCallSummary(String toolName, String argumentsJson) {
        if (com.shimeta.service.KnowledgeSearchSession.TOOL_NAME.equals(toolName) && currentKnowledge.get() != null) {
            try {
                return "检索知识库 · " + objectMapper.readTree(argumentsJson).path("query").asText("");
            } catch (Exception ignored) {
                return "检索知识库";
            }
        }
        if (com.shimeta.skill.SkillSession.TOOL_NAME.equals(toolName) && currentSkills.get() != null) {
            try {
                return "加载技能 · " + objectMapper.readTree(argumentsJson).path("name").asText("");
            } catch (Exception ignored) {
                return "加载技能";
            }
        }
        com.shimeta.mcp.McpToolSpec mcpTool = findMcpTool(toolName);
        String cleanName = mcpTool != null
                ? "MCP " + mcpTool.serverName() + " · " + mcpTool.toolName()
                : toolName.replace('_', '.');
        try {
            JsonNode node = objectMapper.readTree(argumentsJson);
            if (node.isObject() && node.size() > 0) {
                List<String> parts = new ArrayList<>();
                node.fields().forEachRemaining(e -> parts.add(e.getKey() + "=" + e.getValue().asText()));
                return cleanName + " (" + String.join(", ", parts) + ")";
            }
        } catch (Exception ignored) {
        }
        return cleanName;
    }

    private String handleGetCurrentTime(JsonNode root) {
        String tz = firstText(root, "timezone", platformText("time_get_current_time", "timezone", "Asia/Shanghai"));
        ZoneId zone = safeZone(tz);
        tz = zone.getId();
        ZonedDateTime now = ZonedDateTime.now(zone);
        String formatted = now.format(dateTimeFormatter(platformText("time_get_current_time", "format", "yyyy-MM-dd HH:mm:ss")));
        String weekday = now.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.CHINESE);
        return String.format("当前系统时间查询成功：【%s】时间为 %s (%s, 时区偏移: %s)",
                tz, formatted, weekday, now.getOffset().getId());
    }

    private String handleCalculateWeekday(JsonNode root) {
        String dateStr = root.path("date").asText();
        if (dateStr == null || dateStr.isBlank()) {
            dateStr = LocalDate.now().toString();
        }
        LocalDate date = LocalDate.parse(dateStr.trim().replace("/", "-"));
        String weekday = date.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.CHINESE);
        return String.format("星期计算成功：%s 是 %s", dateStr, weekday);
    }

    private String handleConvertTimezone(JsonNode root) {
        String dtStr = root.path("datetime").asText();
        String fromTz = firstText(root, "from_timezone", platformText("time_convert_timezone", "timezone", "Asia/Shanghai"));
        String toTz = root.path("to_timezone").asText("America/New_York");
        DateTimeFormatter fmt = dateTimeFormatter(platformText("time_convert_timezone", "format", "yyyy-MM-dd HH:mm:ss"));
        LocalDateTime ldt = LocalDateTime.parse(dtStr.replace("T", " ").trim(), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        ZonedDateTime srcZdt = ldt.atZone(ZoneId.of(fromTz));
        ZonedDateTime dstZdt = srcZdt.withZoneSameInstant(ZoneId.of(toTz));
        return String.format("时区换算成功：原时间 %s (%s) 对应 %s 的时间为：%s (%s)",
                dtStr, fromTz, toTz, dstZdt.format(fmt), dstZdt.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.CHINESE));
    }

    private String handleTimestampConverter(JsonNode root) {
        if (root.has("timestamp") && !root.path("timestamp").isNull()) {
            long ts = root.path("timestamp").asLong();
            Instant instant = ts > 9999999999L ? Instant.ofEpochMilli(ts) : Instant.ofEpochSecond(ts);
            ZoneId zone = safeZone(platformText("time_timestamp_converter", "timezone", "Asia/Shanghai"));
            ZonedDateTime zdt = instant.atZone(zone);
            return String.format("时间戳转换成功：Unix时间戳 %d 对应的 %s 时间为：%s",
                    ts, zone.getId(), zdt.format(dateTimeFormatter(platformText("time_timestamp_converter", "format", "yyyy-MM-dd HH:mm:ss"))));
        } else if (root.has("datetime")) {
            String dt = root.path("datetime").asText();
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
            LocalDateTime ldt = LocalDateTime.parse(dt.replace("T", " "), fmt);
            long epochSec = ldt.atZone(safeZone(platformText("time_timestamp_converter", "timezone", "Asia/Shanghai"))).toEpochSecond();
            return String.format("时间转换成功：%s 对应的Unix时间戳为：%d (秒级) / %d (毫秒级)",
                    dt, epochSec, epochSec * 1000L);
        }
        return "时间戳转换错误：请提供 timestamp 或 datetime 参数";
    }

    private String handleDateCalculator(JsonNode root) {
        LocalDate base = root.has("base_date") && !root.path("base_date").asText().isBlank()
                ? LocalDate.parse(root.path("base_date").asText().trim().replace("/", "-"))
                : LocalDate.now();

        if (root.has("target_date") && !root.path("target_date").asText().isBlank()) {
            LocalDate target = LocalDate.parse(root.path("target_date").asText().trim().replace("/", "-"));
            long days = ChronoUnit.DAYS.between(base, target);
            return String.format("日期跨度计算成功：%s 与 %s 之间相差 %d 天", base, target, Math.abs(days));
        } else if (root.has("days_offset")) {
            long offset = root.path("days_offset").asLong();
            LocalDate res = base.plusDays(offset);
            String weekday = res.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.CHINESE);
            return String.format("日期推算成功：%s 偏移 %d 天后的日期为：%s (%s)",
                    base, offset, res, weekday);
        }
        return String.format("当前日期基准：%s (星期 %s)", base, base.getDayOfWeek().getValue());
    }

    private String handleBochaWebSearch(JsonNode root) {
        String query = root.path("query").asText("");
        String apiKey = root.path("apiKey").asText("");
        if (apiKey == null || apiKey.isBlank()) {
            apiKey = currentContextBochaApiKey.get();
        }
        if (apiKey == null || apiKey.isBlank()) {
            apiKey = configuredBochaApiKey;
        }
        if (apiKey == null || apiKey.isBlank()) {
            return String.format("【联网检索插件】已触发 Bocha Web Search，检索关键词: [%s]。提示：尚未检测到有效的 Bocha API Key，请到左侧「工具管理」配置联网检索的平台密钥。", query);
        }
        if (apiKey.equalsIgnoreCase("mock") || apiKey.startsWith("test-mock") || apiKey.startsWith("demo-")) {
            return String.format("【联网检索结果 (模拟通道)】针对关键词 [%s] 获取到最新权威信息：\n" +
                    "1. 标题: 深圳市气象台最新天气预报与气象灾害预警\n" +
                    "   摘要: 深圳明天白天多云转阴天，有阵雨或局部中雨，气温24℃-31℃，偏南风2-3级，相对湿度70%%-95%%，外出建议携带雨具。\n" +
                    "   来源: 深圳市气象局官网 (http://weather.sz.gov.cn)\n" +
                    "2. 标题: 华南主要城市近期天气与降水展望\n" +
                    "   摘要: 华南沿海受偏南暖湿气流影响，局地对流活跃，早晚温差适宜，午后雷阵雨概率较高。\n" +
                    "   来源: 中国天气网", query);
        }
        try {
            String requestBody = objectMapper.writeValueAsString(Map.of(
                    "query", query,
                    "count", platformInt("bocha_web_search", "count", 5),
                    "freshness", platformText("bocha_web_search", "freshness", "noLimit"),
                    "summary", platformBoolean("bocha_web_search", "summary", true)
            ));
            HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.bochaai.com/v1/web-search"))
                    .timeout(Duration.ofSeconds(12))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return parseBochaResponse(query, response.body());
            } else {
                return String.format("【联网检索提示】Bocha API 返回状态码 %d: %s", response.statusCode(), truncate(response.body(), 200));
            }
        } catch (Exception e) {
            log.error("Bocha web search 异常 [query={}]: {}", query, e.getMessage(), e);
            return String.format("【联网检索异常】请求 Bocha 接口失败: %s", e.getMessage());
        }
    }

    private String parseBochaResponse(String query, String responseBody) {
        try {
            JsonNode root = objectMapper.readTree(responseBody);
            JsonNode values = root.path("data").path("webPages").path("value");
            if (values.isArray() && !values.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"));
                String todayStr = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
                sb.append(String.format("【联网检索结果】（当前物理世界基准日期：%s）针对关键词 [%s]，Bocha 检索到以下最新互联网资讯（提示：列表中发布时间为各网页的历史发布时刻，切勿误当做今天的真实日期）：\n\n", todayStr, query));
                int idx = 1;
                for (JsonNode item : values) {
                    String title = item.path("name").asText("");
                    String summary = item.hasNonNull("summary") ? item.path("summary").asText("") : item.path("snippet").asText("");
                    String url = item.path("url").asText("");
                    String siteName = item.path("siteName").asText("");
                    String date = item.path("datePublished").asText("");

                    sb.append(idx++).append(". ").append(title.isBlank() ? "互联网网页资讯" : title);
                    if (!siteName.isBlank()) {
                        sb.append("（来源: ").append(siteName).append("）");
                    }
                    if (!date.isBlank()) {
                        String shortDate = date.length() > 10 ? date.substring(0, 10) : date;
                        sb.append(" [").append(shortDate).append("]");
                    }
                    sb.append("\n");
                    if (!summary.isBlank()) {
                        sb.append("   摘要内容: ").append(summary.trim()).append("\n");
                    }
                    if (!url.isBlank()) {
                        sb.append("   网页参考: ").append(url.trim()).append("\n");
                    }
                    sb.append("\n");
                    if (idx > 5) break;
                }
                return sb.toString().trim();
            }

            if (root.has("data") && root.get("data").isTextual()) {
                return String.format("【联网检索结果】针对关键词 [%s]：\n%s", query, root.get("data").asText());
            }
            return String.format("【联网检索完成】未检索到关于 [%s] 的详细网页记录。", query);
        } catch (Exception e) {
            log.warn("解析 Bocha 响应数据异常: {}", e.getMessage());
            return String.format("【联网检索数据已返回】针对关键词 [%s]，原始内容如下：\n%s", query, truncate(responseBody, 800));
        }
    }

    // ==================== DeepSeek 联网搜索 ====================

    private String handleDeepSeekWebSearch(JsonNode root) {
        String query = root.path("query").asText("").trim();
        if (query.isEmpty()) {
            return "【联网检索提示】搜索关键词为空，请提供要检索的内容。";
        }
        if (query.length() > 128) {
            query = query.substring(0, 128);
        }
        String apiKey = currentContextDeepSeekKey.get();
        if (apiKey == null || apiKey.isBlank()) {
            return String.format("【联网检索插件】已触发 DeepSeek 联网搜索，检索关键词: [%s]。提示：未找到可用的 DeepSeek Key，请在「模型网关」配置 DeepSeek 通道，或在「工具管理」为 DeepSeek 联网搜索单独填写 Key。", query);
        }
        int count = Math.max(1, Math.min(10, platformInt("deepseek_web_search", "count", 5)));
        try {
            HttpResponse<String> response = postDeepSeekSearch(apiKey, Map.of("query", query, "count", count), 12);
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return formatDeepSeekResults(query, response.body(), count);
            }
            return String.format("【联网检索提示】DeepSeek 搜索返回 %d：%s", response.statusCode(), deepSeekErrorHint(response.statusCode()));
        } catch (Exception e) {
            log.error("DeepSeek web search 异常 [query={}]: {}", query, e.getMessage(), e);
            return String.format("【联网检索异常】请求 DeepSeek 搜索失败: %s", e.getMessage());
        }
    }

    private HttpResponse<String> postDeepSeekSearch(String apiKey, Map<String, Object> body, int timeoutSeconds) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(deepSeekSearchUrl))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** 整理成与博查一致的格式：标题（来源）[日期] + 长摘要 + 网址；按相关度排序，只取前 count 条 */
    String formatDeepSeekResults(String query, String responseBody, int count) {
        try {
            JsonNode results = objectMapper.readTree(responseBody).path("results");
            if (!results.isArray() || results.isEmpty()) {
                return String.format("【联网检索完成】未检索到关于 [%s] 的网页记录。", query);
            }
            List<JsonNode> items = new ArrayList<>();
            results.forEach(items::add);
            items.sort((a, b) -> Double.compare(b.path("rerank_score").asDouble(0), a.path("rerank_score").asDouble(0)));
            String today = ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).format(DateTimeFormatter.ofPattern("yyyy-MM-dd"));
            StringBuilder sb = new StringBuilder(String.format(
                    "【联网检索结果】（当前物理世界基准日期：%s）针对关键词 [%s]，DeepSeek 检索到以下互联网资讯（提示：列表中发布时间为各网页的历史发布时刻，切勿误当做今天的真实日期）：\n\n", today, query));
            int idx = 1;
            for (JsonNode item : items) {
                if (idx > count) {
                    break;
                }
                String title = item.path("title").asText("");
                String siteName = item.path("site_name").asText("");
                String date = item.path("date").asText("");
                String summary = item.path("summary").asText("");
                if (summary.isBlank()) {
                    summary = item.path("snippet").asText("");
                }
                String url = item.path("url").asText("");
                sb.append(idx++).append(". ").append(title.isBlank() ? "互联网网页资讯" : title);
                if (!siteName.isBlank() && !"null".equals(siteName)) {
                    sb.append("（来源: ").append(siteName).append("）");
                }
                if (!date.isBlank() && !"null".equals(date)) {
                    sb.append(" [").append(date.length() > 10 ? date.substring(0, 10) : date).append("]");
                }
                sb.append("\n");
                if (!summary.isBlank()) {
                    sb.append("   摘要内容: ").append(summary.trim()).append("\n");
                }
                if (!url.isBlank()) {
                    sb.append("   网页参考: ").append(url.trim()).append("\n");
                }
                sb.append("\n");
            }
            return sb.toString().trim();
        } catch (Exception e) {
            log.warn("解析 DeepSeek 搜索响应异常: {}", e.getMessage());
            return String.format("【联网检索数据已返回】针对关键词 [%s]，原始内容如下：\n%s", query, truncate(responseBody, 800));
        }
    }

    private static String deepSeekErrorHint(int status) {
        return switch (status) {
            case 401 -> "Key 无效，请检查 DeepSeek 通道或工具的 Key";
            case 402 -> "DeepSeek 账户余额不足，请充值";
            case 429 -> "请求过于频繁，请稍后再试";
            case 400 -> "搜索参数无效";
            default -> "服务暂不可用，请稍后再试";
        };
    }

    public Map<String, Object> testHotList() {
        return HotListTool.test(httpClient, objectMapper);
    }

    public Map<String, Object> testDeepSeekSearch(String apiKey) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (apiKey == null || apiKey.isBlank()) {
            result.put("success", false);
            result.put("code", 400);
            result.put("message", "测试未通过：工具未单独填写 Key，模型网关里也没有配置 DeepSeek 通道的 Key。");
            return result;
        }
        long start = System.currentTimeMillis();
        try {
            HttpResponse<String> response = postDeepSeekSearch(apiKey.trim(), Map.of("query", "DeepSeek", "count", 1), 8);
            long latency = System.currentTimeMillis() - start;
            result.put("latencyMs", latency);
            result.put("code", response.statusCode());
            boolean ok = response.statusCode() >= 200 && response.statusCode() < 300;
            result.put("success", ok);
            result.put("message", ok
                    ? String.format("连接成功！DeepSeek 搜索服务可用，响应耗时 %d ms", latency)
                    : String.format("连接失败 (HTTP %d)：%s", response.statusCode(), deepSeekErrorHint(response.statusCode())));
        } catch (Exception e) {
            result.put("success", false);
            result.put("latencyMs", System.currentTimeMillis() - start);
            result.put("message", "网络连接失败：" + e.getMessage());
        }
        return result;
    }

    public boolean hasSystemBochaKey() {
        return !configuredBochaApiKey.isBlank();
    }

    public Map<String, Object> testSystemBochaConnection() {
        if (!hasSystemBochaKey()) throw new IllegalArgumentException("系统未配置博查 Key");
        return testBochaConnection(configuredBochaApiKey);
    }

    public Map<String, Object> testBochaConnection(String customApiKey) {
        Map<String, Object> result = new LinkedHashMap<>();
        String effectiveKey = (customApiKey != null && !customApiKey.isBlank())
                ? customApiKey.trim()
                : currentContextBochaApiKey.get();

        if (effectiveKey == null || effectiveKey.isBlank()) {
            effectiveKey = configuredBochaApiKey;
        }

        if (effectiveKey == null || effectiveKey.isBlank()) {
            result.put("success", false);
            result.put("message", "测试未通过：尚未填写 API Key，且系统环境变量 BOCHA_API_KEY 未配置。");
            result.put("code", 400);
            return result;
        }

        if (effectiveKey.equalsIgnoreCase("mock") || effectiveKey.startsWith("test-mock") || effectiveKey.startsWith("demo-")) {
            result.put("success", true);
            result.put("message", "【模拟测试通过】Bocha API 密钥有效，模拟通道响应正常！");
            result.put("latencyMs", 68L);
            result.put("code", 200);
            return result;
        }

        long start = System.currentTimeMillis();
        try {
            String requestBody = objectMapper.writeValueAsString(Map.of(
                    "query", "ping test",
                    "count", 1,
                    "freshness", "noLimit",
                    "summary", false
            ));

            HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.bochaai.com/v1/web-search"))
                    .timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + effectiveKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            long latency = System.currentTimeMillis() - start;
            result.put("latencyMs", latency);
            result.put("code", response.statusCode());

            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                result.put("success", true);
                result.put("message", String.format("连接成功！Bocha 搜索服务可用，响应耗时 %d ms", latency));
            } else if (response.statusCode() == 401 || response.statusCode() == 403) {
                result.put("success", false);
                result.put("message", String.format("鉴权失败 (HTTP %d)：API Key 无效或未授权，请检查填写的密钥", response.statusCode()));
            } else {
                result.put("success", false);
                result.put("message", String.format("连接异常 (HTTP %d)：%s", response.statusCode(), truncate(response.body(), 120)));
            }
        } catch (Exception e) {
            long latency = System.currentTimeMillis() - start;
            result.put("success", false);
            result.put("latencyMs", latency);
            result.put("message", "网络连接失败：" + e.getMessage());
        }
        return result;
    }

    private String handleCustomOrUnknown(String toolName, JsonNode root) {
        HttpToolSpec spec = findHttpTool(toolName);
        if (spec != null) {
            return handleHttpTool(spec, root.path("query").asText(""));
        }
        return "未知工具: " + toolName;
    }

    private HttpToolSpec findHttpTool(String toolName) {
        List<HttpToolSpec> specs = currentHttpTools.get();
        if (specs == null || toolName == null) {
            return null;
        }
        return specs.stream()
                .filter(spec -> toolName.equalsIgnoreCase(spec.getCode()) || toolName.equalsIgnoreCase(spec.getName()))
                .findFirst()
                .orElse(null);
    }

    public Map<String, Object> testHttpTool(HttpToolSpec spec) {
        Map<String, Object> result = new LinkedHashMap<>();
        long start = System.currentTimeMillis();
        try {
            String body = handleHttpTool(spec, "ping");
            result.put("success", body != null && !body.startsWith("【自定义工具失败】"));
            result.put("message", result.get("success").equals(true) ? "自定义工具接口可访问" : body);
            result.put("latencyMs", System.currentTimeMillis() - start);
        } catch (Exception e) {
            result.put("success", false);
            result.put("message", e.getMessage());
            result.put("latencyMs", System.currentTimeMillis() - start);
        }
        return result;
    }

    private String handleHttpTool(HttpToolSpec spec, String query) {
        if (spec.getUrl() == null || spec.getUrl().isBlank()) {
            return "【自定义工具失败】未配置 HTTP 接口地址";
        }
        if (urlValidator != null) {
            urlValidator.validateProviderBaseUrl(spec.getUrl());
        }
        String method = spec.getMethod() == null || spec.getMethod().isBlank() ? "POST" : spec.getMethod().trim().toUpperCase(Locale.ROOT);
        String url = spec.getUrl().replace("{{query}}", query == null ? "" : query);
        int timeout = spec.getTimeoutSeconds() > 0 ? spec.getTimeoutSeconds() : 8;
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeout));
            if (spec.getApiKey() != null && !spec.getApiKey().isBlank()) {
                builder.header("Authorization", "Bearer " + spec.getApiKey());
            }
            if ("GET".equals(method)) {
                if (!url.contains("{{query}}") && query != null && !query.isBlank() && !url.contains("query=")) {
                    String sep = url.contains("?") ? "&" : "?";
                    builder.uri(URI.create(url + sep + "query=" + java.net.URLEncoder.encode(query, StandardCharsets.UTF_8)));
                }
                builder.GET();
            } else {
                String payload = objectMapper.writeValueAsString(Map.of("query", query == null ? "" : query));
                builder.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return String.format("【自定义工具 %s】调用成功：\n%s", spec.getName(), truncate(response.body(), 1200));
            }
            return String.format("【自定义工具失败】HTTP %d：%s", response.statusCode(), truncate(response.body(), 240));
        } catch (IllegalArgumentException e) {
            return "【自定义工具失败】" + e.getMessage();
        } catch (Exception e) {
            log.error("自定义 HTTP 工具异常 [{}]: {}", spec.getCode(), e.getMessage(), e);
            return "【自定义工具失败】" + e.getMessage();
        }
    }

    private String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }

    private String firstText(JsonNode root, String field, String fallback) {
        String value = root.path(field).asText("");
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value;
    }

    private String platformText(String toolCode, String key, String fallback) {
        Map<String, Map<String, Object>> configs = currentPlatformConfigs.get();
        if (configs == null) {
            return fallback;
        }
        Map<String, Object> config = configs.get(toolCode);
        if (config == null || config.get(key) == null) {
            return fallback;
        }
        String value = String.valueOf(config.get(key)).trim();
        return value.isBlank() ? fallback : value;
    }

    private int platformInt(String toolCode, String key, int fallback) {
        try {
            return Integer.parseInt(platformText(toolCode, key, String.valueOf(fallback)));
        } catch (Exception e) {
            return fallback;
        }
    }

    private boolean platformBoolean(String toolCode, String key, boolean fallback) {
        String value = platformText(toolCode, key, String.valueOf(fallback));
        return "true".equalsIgnoreCase(value) || "1".equals(value);
    }

    private ZoneId safeZone(String tz) {
        try {
            return ZoneId.of(tz);
        } catch (Exception e) {
            return ZoneId.of("Asia/Shanghai");
        }
    }

    private DateTimeFormatter dateTimeFormatter(String pattern) {
        if (pattern == null || pattern.isBlank() || "ISO-8601".equalsIgnoreCase(pattern)) {
            return DateTimeFormatter.ISO_OFFSET_DATE_TIME;
        }
        try {
            return DateTimeFormatter.ofPattern(pattern);
        } catch (Exception e) {
            return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        }
    }
}
