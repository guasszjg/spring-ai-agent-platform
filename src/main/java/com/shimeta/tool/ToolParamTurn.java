package com.shimeta.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 工具参数绑定变量：智能体把某个工具的参数绑定到自定义变量后，该参数不再发给模型，
 * 调用工具时由平台用本次请求的变量值填入。绑定写在 tools_config 每个工具的 config.paramBindings 里，
 * 形如 {"device_id": "nav_device"}。
 */
public final class ToolParamTurn {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern PARAM = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]{0,63}$");
    private static final Pattern VARIABLE = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]{0,31}$");
    private static final int MAX_PER_TOOL = 10;
    /** 函数名 → (参数 → 变量值，变量没填时为 null) */
    private static final ThreadLocal<Map<String, Map<String, String>>> ACTIVE = new ThreadLocal<>();

    private ToolParamTurn() {
    }

    /** 从 tools_config 读出已启用工具的参数绑定：函数名 → (参数 → 变量名)。格式不对的条目直接忽略 */
    public static Map<String, Map<String, String>> parse(String toolsConfig) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        if (toolsConfig == null || toolsConfig.isBlank()) return result;
        try {
            JsonNode root = MAPPER.readTree(toolsConfig);
            if (!root.isArray()) return result;
            for (JsonNode item : root) {
                if (!item.path("enabled").asBoolean(true)) continue;
                String name = item.path("name").asText("");
                JsonNode bindings = item.path("config").path("paramBindings");
                if (name.isBlank() || !bindings.isObject()) continue;
                Map<String, String> map = new LinkedHashMap<>();
                bindings.fields().forEachRemaining(e -> map.put(e.getKey(), e.getValue().asText("")));
                Map<String, String> clean = sanitize(map);
                if (!clean.isEmpty()) result.put(name, clean);
            }
        } catch (Exception ignored) {
            // 配置损坏时视为没有绑定
        }
        return result;
    }

    /** 调试页草稿：同样只保留格式正确的条目 */
    public static Map<String, Map<String, String>> sanitizeAll(Map<String, Map<String, String>> raw) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        if (raw == null) return result;
        raw.forEach((tool, map) -> {
            if (tool == null || tool.isBlank()) return;
            Map<String, String> clean = sanitize(map);
            if (!clean.isEmpty()) result.put(tool, clean);
        });
        return result;
    }

    private static Map<String, String> sanitize(Map<String, String> raw) {
        Map<String, String> clean = new LinkedHashMap<>();
        if (raw == null) return clean;
        raw.forEach((param, variable) -> {
            if (clean.size() >= MAX_PER_TOOL || param == null || variable == null) return;
            String v = variable.strip();
            if (PARAM.matcher(param).matches() && VARIABLE.matcher(v).matches()) clean.put(param, v);
        });
        return clean;
    }

    /** 本次对话生效：bindings 为 函数名 → (参数 → 变量名)，inputs 为已解析（含默认值）的变量 */
    public static void begin(Map<String, Map<String, String>> bindings, Map<String, String> inputs) {
        if (bindings == null || bindings.isEmpty()) {
            ACTIVE.remove();
            return;
        }
        Map<String, Map<String, String>> values = new LinkedHashMap<>();
        bindings.forEach((tool, map) -> {
            Map<String, String> resolved = new LinkedHashMap<>();
            map.forEach((param, variable) -> {
                String value = inputs != null ? inputs.get(variable) : null;
                resolved.put(param, value == null || value.isBlank() ? null : value.strip());
            });
            values.put(tool.toLowerCase(java.util.Locale.ROOT), resolved);
        });
        ACTIVE.set(values);
    }

    public static void clear() {
        ACTIVE.remove();
    }

    private static Map<String, String> of(String functionName) {
        Map<String, Map<String, String>> all = ACTIVE.get();
        if (all == null || functionName == null) return null;
        return all.get(functionName.toLowerCase(java.util.Locale.ROOT));
    }

    public static boolean isBound(String functionName, String param) {
        Map<String, String> map = of(functionName);
        return map != null && map.containsKey(param);
    }

    /** 本次请求里绑定参数的取值；没绑定或变量没填返回 null */
    public static String value(String functionName, String param) {
        Map<String, String> map = of(functionName);
        return map == null ? null : map.get(param);
    }

    /** 发给模型的参数定义去掉已绑定的参数 */
    public static Map<String, Object> hide(String functionName, Map<String, Object> schema) {
        Map<String, String> map = of(functionName);
        if (map == null || schema == null) return schema;
        Map<String, Object> copy = new LinkedHashMap<>(schema);
        if (schema.get("properties") instanceof Map<?, ?> props) {
            Map<Object, Object> fields = new LinkedHashMap<>(props);
            map.keySet().forEach(fields::remove);
            copy.put("properties", fields);
        }
        if (schema.get("required") instanceof List<?> required) {
            copy.put("required", required.stream().filter(k -> !map.containsKey(String.valueOf(k))).toList());
        }
        return copy;
    }

    /**
     * 用变量值覆盖模型给的同名参数。变量没填时抛 IllegalArgumentException，由调用方转成工具失败提示。
     * 参数定义要求数字或布尔时按类型转换。
     */
    public static Map<String, Object> inject(String functionName, Map<String, Object> schema, Map<String, Object> args) {
        Map<String, String> map = of(functionName);
        if (map == null) return args;
        Map<String, Object> copy = new LinkedHashMap<>(args != null ? args : Map.of());
        Object props = schema != null ? schema.get("properties") : null;
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getValue() == null) {
                throw new IllegalArgumentException("参数「" + e.getKey() + "」绑定的变量没有填写，无法调用该工具");
            }
            String type = props instanceof Map<?, ?> p && p.get(e.getKey()) instanceof Map<?, ?> def
                    && def.get("type") instanceof String t ? t : "string";
            copy.put(e.getKey(), convert(e.getKey(), e.getValue(), type));
        }
        return copy;
    }

    private static Object convert(String param, String value, String type) {
        try {
            return switch (type) {
                case "integer" -> Long.parseLong(value);
                case "number" -> new java.math.BigDecimal(value);
                case "boolean" -> {
                    if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) throw new NumberFormatException();
                    yield Boolean.parseBoolean(value);
                }
                default -> value;
            };
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("参数「" + param + "」需要" + type + "，绑定的变量值「" + value + "」格式不对");
        }
    }
}
