package com.shimeta.controller;

import com.shimeta.mcp.McpToolInvoker;
import com.shimeta.mcp.McpToolSpec;
import com.shimeta.security.OpenApiContext;
import com.shimeta.service.WorkflowTaskService;
import com.shimeta.service.WorkflowToolService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工作流作为 MCP 服务（Streamable HTTP，无会话，只回 JSON）。
 * 鉴权沿用开放凭证；能看到的工具就是这把凭证能调用的已上线工作流。
 */
@RestController
@RequestMapping("/open/v1/mcp")
public class OpenMcpController {

    static final String PROTOCOL = "2025-06-18";

    private final WorkflowToolService tools;

    public OpenMcpController(WorkflowToolService tools) {
        this.tools = tools;
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> handle(@RequestBody Map<String, Object> request) {
        Object id = request.get("id");
        String method = String.valueOf(request.get("method"));
        // 通知没有 id，不用回内容
        if (id == null) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).build();
        }
        OpenApiContext ctx = OpenApiContext.get();
        Map<?, ?> params = request.get("params") instanceof Map<?, ?> p ? p : Map.of();
        return switch (method) {
            case "initialize" -> result(id, Map.of(
                    "protocolVersion", params.get("protocolVersion") instanceof String v ? v : PROTOCOL,
                    "capabilities", Map.of("tools", Map.of()),
                    "serverInfo", Map.of("name", "agentmatrix-workflows", "version", "3.0")));
            case "ping" -> result(id, Map.of());
            case "tools/list" -> result(id, Map.of("tools", tools.specs(ctx).stream().map(s -> Map.of(
                    "name", name(s), "title", s.title(), "description", s.description(),
                    "inputSchema", s.inputSchema())).toList()));
            case "tools/call" -> call(id, ctx, params);
            default -> error(id, -32601, "不支持的方法：" + method);
        };
    }

    private ResponseEntity<Map<String, Object>> call(Object id, OpenApiContext ctx, Map<?, ?> params) {
        List<McpToolSpec> allowed = tools.specs(ctx);
        McpToolSpec spec = allowed.stream().filter(s -> name(s).equals(params.get("name"))).findFirst().orElse(null);
        if (spec == null) {
            return error(id, -32602, "工具不存在，或不在当前凭证范围内");
        }
        Map<String, Object> arguments = new LinkedHashMap<>();
        if (params.get("arguments") instanceof Map<?, ?> a) {
            a.forEach((k, v) -> arguments.put(String.valueOf(k), v));
        }
        String text = tools.run(spec.toolName(), arguments,
                new WorkflowTaskService.Origin("mcp", null, null, ctx, null));
        boolean failed = text != null && text.startsWith(McpToolInvoker.FAILURE_PREFIX);
        return result(id, Map.of("content", List.of(Map.of("type", "text", "text", text == null ? "" : text)),
                "isError", failed));
    }

    private static String name(McpToolSpec spec) {
        return "workflow_" + spec.toolName().replace("-", "");
    }

    private static ResponseEntity<Map<String, Object>> result(Object id, Object result) {
        return ResponseEntity.ok(Map.of("jsonrpc", "2.0", "id", id, "result", result));
    }

    private static ResponseEntity<Map<String, Object>> error(Object id, int code, String message) {
        return ResponseEntity.ok(Map.of("jsonrpc", "2.0", "id", id, "error", Map.of("code", code, "message", message)));
    }
}
