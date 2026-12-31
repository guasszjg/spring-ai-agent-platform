package com.shimeta.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.mcp.McpToolInvoker;
import com.shimeta.mcp.McpToolSpec;
import com.shimeta.security.CurrentActor;
import com.shimeta.security.OpenApiContext;
import com.shimeta.security.OpenApiScopes;
import com.shimeta.workflow.WorkflowDefinition;
import com.shimeta.workflow.WorkflowRecord;
import com.shimeta.workflow.WorkflowRecordRepository;
import com.shimeta.workflow.WorkflowTask;
import com.shimeta.workflow.WorkflowVersionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 把已上线的工作流当工具用：给智能体勾选，或经 MCP 协议给别的系统调用。
 * 执行走单次任务，按工作流负责人的身份，记在任务记录里。
 */
@Service
public class WorkflowToolService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowToolService.class);
    public static final String SERVER_ID = "workflow";
    public static final String PREFIX = "mcp_workflow_";
    private static final long WAIT_SECONDS = 90;

    private final WorkflowRecordRepository workflows;
    private final WorkflowVersionRepository versions;
    private final WorkflowTaskService tasks;
    private final ObjectMapper json = new ObjectMapper();

    public WorkflowToolService(WorkflowRecordRepository workflows, WorkflowVersionRepository versions,
                               @Lazy WorkflowTaskService tasks) {
        this.workflows = workflows;
        this.versions = versions;
        this.tasks = tasks;
    }

    /** 智能体负责人名下、已上线的工作流 */
    public List<McpToolSpec> specs(String ownerId) {
        if (ownerId == null) {
            return List.of();
        }
        return online().filter(w -> ownerId.equals(w.getOwnerId())).map(this::spec).toList();
    }

    /** 智能体编排页的工具列表 */
    public List<Map<String, Object>> views(CurrentActor actor) {
        return specs(actor.getUserId()).stream().map(s -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", s.toolName());
            view.put("serverId", SERVER_ID);
            view.put("serverName", "工作流");
            view.put("serverSlug", SERVER_ID);
            view.put("toolName", s.title());
            view.put("functionName", s.functionName());
            view.put("title", s.title());
            view.put("description", s.description());
            view.put("inputSchema", s.inputSchema());
            view.put("writeOperation", false);
            return view;
        }).toList();
    }

    /** 智能体调用；返回的文字直接交给模型 */
    public String call(McpToolSpec spec, String argumentsJson) {
        return run(spec.toolName(), arguments(argumentsJson), new WorkflowTaskService.Origin("agent", null, null, null, null));
    }

    /** 这把凭证能调的工作流 */
    public List<McpToolSpec> specs(OpenApiContext ctx) {
        if (ctx == null || ctx.getKey() == null || !ctx.hasScope(OpenApiScopes.WORKFLOWS_RUN)) {
            return List.of();
        }
        List<String> allowed = ctx.getKey().getWorkflowScope();
        CurrentActor actor = ctx.asActor();
        if (actor.isViewer()) {
            return List.of();
        }
        return online().filter(w -> allowed.isEmpty() || allowed.contains(w.getId()))
                .filter(w -> actor.isSuperAdmin() || w.getOwnerId().equals(actor.getUserId()))
                .map(this::spec).toList();
    }

    public String run(String workflowId, Map<String, Object> arguments, WorkflowTaskService.Origin origin) {
        Map<String, Object> inputs = new LinkedHashMap<>(arguments);
        Object message = inputs.remove("message");
        try {
            var view = tasks.submit(workflowId,
                            new WorkflowTaskService.Item(message == null ? null : String.valueOf(message), inputs), origin)
                    .get(WAIT_SECONDS, TimeUnit.SECONDS);
            return WorkflowTask.DONE.equals(view.status()) ? view.reply()
                    : McpToolInvoker.FAILURE_PREFIX + view.error();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return McpToolInvoker.FAILURE_PREFIX + "已中断";
        } catch (Exception e) {
            log.warn("工作流工具调用失败 {}: {}", workflowId, e.getMessage());
            return McpToolInvoker.FAILURE_PREFIX + (e instanceof java.util.concurrent.TimeoutException
                    ? "工作流执行超时" : e.getMessage());
        }
    }

    private Map<String, Object> arguments(String text) {
        if (text == null || text.isBlank()) {
            return Map.of();
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = json.readValue(text, Map.class);
            return map == null ? Map.of() : map;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return Map.of("message", text);
        }
    }

    private java.util.stream.Stream<WorkflowRecord> online() {
        return workflows.findAll().stream().filter(w -> WorkflowRecord.ONLINE.equals(w.getReleaseState()));
    }

    private McpToolSpec spec(WorkflowRecord record) {
        String about = record.getDescription() == null || record.getDescription().isBlank()
                ? "执行工作流「" + record.getName() + "」" : record.getName() + "：" + record.getDescription();
        return new McpToolSpec(PREFIX + record.getId().replace("-", ""), SERVER_ID, "工作流", record.getId(),
                record.getName(), about, schema(record), false);
    }

    /** message 加上开始节点声明的输入变量 */
    private Map<String, Object> schema(WorkflowRecord record) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("message", Map.of("type", "string", "description", "交给工作流处理的话或问题"));
        List<String> required = new ArrayList<>(List.of("message"));
        WorkflowDefinition definition = online(record);
        if (definition != null) {
            for (var node : definition.nodes()) {
                if (!WorkflowDefinition.START.equals(node.type()) || !(node.config().get("inputs") instanceof List<?> declared)) {
                    continue;
                }
                for (Object o : declared) {
                    if (!(o instanceof Map<?, ?> m) || Boolean.TRUE.equals(m.get("fromTerminal"))) {
                        continue;
                    }
                    String name = String.valueOf(m.get("name"));
                    String type = m.get("type") == null ? "string" : String.valueOf(m.get("type"));
                    properties.put(name, Map.of("type", type));
                    if (Boolean.TRUE.equals(m.get("required"))) {
                        required.add(name);
                    }
                }
            }
        }
        return Map.of("type", "object", "properties", properties, "required", required);
    }

    private WorkflowDefinition online(WorkflowRecord record) {
        return versions.findById(record.getOnlineVersionId()).map(v -> {
            try {
                return json.readValue(v.getDefinition(), WorkflowDefinition.class);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                return null;
            }
        }).orElse(null);
    }
}
