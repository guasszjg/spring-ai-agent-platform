package com.shimeta.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.OutboundUrlValidator;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工作流的 HTTP 请求节点。地址不能指向本机和内网（除非平台打开了内网放行），不跟随跳转，
 * 响应最多读 64 KB；密钥只在这里代入，响应里回显的密钥会打码。
 */
@Component
public class WorkflowHttp {

    static final int MAX_RESPONSE = 64 * 1024;
    public static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private static final Set<String> FORBIDDEN = Set.of("host", "content-length", "connection", "upgrade", "expect",
            "transfer-encoding");
    private static final Pattern HEADER = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,100}");

    private final OutboundUrlValidator validator;
    /** 单位内网用了公网段地址时，按 IP 前缀补充禁止，如 192.9. */
    private final List<String> blocked = new java.util.ArrayList<>();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json = new ObjectMapper();

    /** 内网访问单独控制：模型通道放行内网不代表工作流里能随便请求内网 */
    @org.springframework.beans.factory.annotation.Autowired
    public WorkflowHttp(@org.springframework.beans.factory.annotation.Value("${app.workflow.http-allow-private:false}") boolean allowPrivate,
                        @org.springframework.beans.factory.annotation.Value("${app.workflow.http-blocked-prefixes:}") List<String> blockedPrefixes) {
        this(new OutboundUrlValidator(allowPrivate));
        blockedPrefixes.stream().map(String::strip).filter(p -> !p.isEmpty()).forEach(blocked::add);
    }

    WorkflowHttp(OutboundUrlValidator validator) {
        this.validator = validator;
    }

    public WorkflowExecutor.ToolResult call(Map<String, Object> config, Map<String, Object> variables,
                                            WorkflowEnvService.Env env) {
        String method = String.valueOf(config.getOrDefault("method", "GET")).toUpperCase();
        String url = render(config.get("url"), variables, env, v -> URLEncoder.encode(v, StandardCharsets.UTF_8)
                .replace("+", "%20"));
        validator.validate(url.strip(), "请求地址", false);
        requireNotBlocked(url.strip());
        int timeout = config.get("timeout") instanceof Number n ? Math.max(1, Math.min(30, n.intValue())) : 10;
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url.strip())).timeout(Duration.ofSeconds(timeout));
        boolean jsonBody = false;
        boolean typed = false;
        if (config.get("headers") instanceof List<?> headers) {
            for (Object o : headers) {
                if (!(o instanceof Map<?, ?> m) || !(m.get("name") instanceof String name) || name.isBlank()) {
                    continue;
                }
                name = name.strip();
                if (!HEADER.matcher(name).matches() || FORBIDDEN.contains(name.toLowerCase())) {
                    throw new IllegalArgumentException("不支持的请求头：" + name);
                }
                String value = render(m.get("value"), variables, env, UnaryOperator.identity())
                        .replaceAll("[\\r\\n]+", " ");
                request.header(name, value);
                if ("content-type".equalsIgnoreCase(name)) {
                    typed = true;
                    jsonBody = value.toLowerCase().contains("json");
                }
            }
        }
        String template = config.get("body") instanceof String b ? b : "";
        boolean looksJson = template.strip().startsWith("{") || template.strip().startsWith("[");
        String body = "GET".equals(method) ? "" : render(template, variables, env,
                jsonBody || !typed && looksJson ? this::escape : UnaryOperator.identity());
        if (!typed && looksJson && !"GET".equals(method)) {
            request.header("Content-Type", "application/json; charset=utf-8");
        }
        request.method(method, body.isEmpty() ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        try {
            HttpResponse<InputStream> response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            String text;
            try (InputStream in = response.body()) {
                text = new String(in.readNBytes(MAX_RESPONSE), StandardCharsets.UTF_8);
            }
            for (String secret : env.secrets().values()) {
                if (secret.length() >= 4) {
                    text = text.replace(secret, "****");
                }
            }
            boolean failed = response.statusCode() / 100 != 2;
            if (failed) {
                String brief = text.strip();
                return new WorkflowExecutor.ToolResult("HTTP " + response.statusCode() + " "
                        + (brief.length() > 200 ? brief.substring(0, 200) : brief), true);
            }
            return new WorkflowExecutor.ToolResult(text, false, parse(text));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("请求被中断", e);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("请求失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
        }
    }

    private void requireNotBlocked(String url) {
        if (blocked.isEmpty()) {
            return;
        }
        try {
            for (java.net.InetAddress address : java.net.InetAddress.getAllByName(URI.create(url).getHost())) {
                if (blocked.stream().anyMatch(address.getHostAddress()::startsWith)) {
                    throw new IllegalArgumentException("出于安全考虑，请求地址不能指向内网地址");
                }
            }
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("无法解析请求地址的主机名");
        }
    }

    private Map<?, ?> parse(String text) {
        String s = text.strip();
        try {
            if (s.startsWith("{")) {
                return json.readValue(s, Map.class);
            }
            if (s.startsWith("[")) {
                return Map.of("items", json.readValue(s, List.class));
            }
        } catch (JsonProcessingException ignored) {
            // 不是 JSON 就只给文字
        }
        return null;
    }

    private String escape(String value) {
        try {
            String quoted = json.writeValueAsString(value);
            return quoted.substring(1, quoted.length() - 1);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 环境变量原样代入（地址和密钥要整段用），其他引用按所在位置编码 */
    static String render(Object template, Map<String, Object> variables, WorkflowEnvService.Env env,
                         UnaryOperator<String> encode) {
        if (!(template instanceof String s)) {
            return "";
        }
        Matcher m = WorkflowDefinition.REFERENCE.matcher(s);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String value;
            if (WorkflowDefinition.ENV.equals(m.group(1))) {
                value = env.secrets().containsKey(m.group(2)) ? env.secrets().get(m.group(2))
                        : env.plain().getOrDefault(m.group(2), "");
            } else {
                Object v = variables.get(m.group(1) + "." + m.group(2));
                value = v == null ? "" : encode.apply(String.valueOf(v));
            }
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        return m.appendTail(out).toString();
    }
}
