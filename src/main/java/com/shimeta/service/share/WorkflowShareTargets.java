package com.shimeta.service.share;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.Agent;
import com.shimeta.model.AgentStatus;
import com.shimeta.model.PromptVariable;
import com.shimeta.workflow.WorkflowDefinition;
import com.shimeta.workflow.WorkflowRecord;
import com.shimeta.workflow.WorkflowRecordRepository;
import com.shimeta.workflow.WorkflowVersionRepository;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 分享链接同时服务智能体和工作流：工作流的链接把 agent_id 记为「wf:编号」，
 * 这里把工作流包装成只有链接用得到的那几项信息的智能体对象。
 */
@Component
public class WorkflowShareTargets {

    public static final String PREFIX = "wf:";

    private final WorkflowRecordRepository workflows;
    private final WorkflowVersionRepository versions;
    private final ObjectMapper json = new ObjectMapper();

    public WorkflowShareTargets(WorkflowRecordRepository workflows, WorkflowVersionRepository versions) {
        this.workflows = workflows;
        this.versions = versions;
    }

    public static boolean isWorkflow(String targetId) {
        return targetId != null && targetId.startsWith(PREFIX);
    }

    public static String workflowId(String targetId) {
        return targetId.substring(PREFIX.length());
    }

    public Optional<Agent> find(String targetId) {
        return workflows.findById(workflowId(targetId)).map(this::asAgent);
    }

    private Agent asAgent(WorkflowRecord record) {
        boolean online = WorkflowRecord.ONLINE.equals(record.getReleaseState());
        Agent agent = new Agent();
        agent.setId(PREFIX + record.getId());
        agent.setName(record.getName());
        agent.setOwnerId(record.getOwnerId());
        agent.setStatus(online ? AgentStatus.RUNNING : AgentStatus.DISABLED);
        // 历史消息里的参考图按这些知识库重新签名
        agent.setKnowledgeBaseIds(online ? knowledgeBases(record.getOnlineVersionId()) : new ArrayList<>());
        agent.setPromptVariables(online ? variables(record.getOnlineVersionId()) : new ArrayList<>());
        return agent;
    }

    private List<String> knowledgeBases(String versionId) {
        List<String> ids = new ArrayList<>();
        if (versionId != null) {
            versions.findById(versionId).ifPresent(version -> {
                try {
                    for (var node : json.readValue(version.getDefinition(), WorkflowDefinition.class).nodes()) {
                        ids.addAll(com.shimeta.workflow.WorkflowResources.knowledgeBaseIds(node));
                    }
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("线上版本内容损坏", e);
                }
            });
        }
        return new ArrayList<>(ids.stream().distinct().toList());
    }

    /** 开始节点里让访客填的项；终端填的不给访客看 */
    private List<PromptVariable> variables(String versionId) {
        List<PromptVariable> result = new ArrayList<>();
        for (Map<?, ?> input : declared(versionId)) {
            if (Boolean.TRUE.equals(input.get("fromTerminal"))) {
                continue;
            }
            PromptVariable v = new PromptVariable();
            String name = String.valueOf(input.get("name"));
            v.setKey(name);
            v.setLabel(input.get("label") instanceof String l && !l.isBlank() ? l : name);
            v.setRequired(Boolean.TRUE.equals(input.get("required")));
            String type = String.valueOf(input.get("type"));
            if ("boolean".equals(type)) {
                v.setType(PromptVariable.TYPE_SELECT);
                v.setOptions(new ArrayList<>(List.of("true", "false")));
            } else {
                v.setType("number".equals(type) ? PromptVariable.TYPE_NUMBER : PromptVariable.TYPE_TEXT);
            }
            result.add(v);
        }
        return result;
    }

    /** 访客填的都是文字，按开始节点声明的类型转换 */
    public Map<String, Object> typedInputs(String targetId, Map<String, Object> given) {
        if (given == null || given.isEmpty()) {
            return given;
        }
        Map<String, Object> result = new LinkedHashMap<>(given);
        String versionId = workflows.findById(workflowId(targetId)).map(WorkflowRecord::getOnlineVersionId).orElse(null);
        for (Map<?, ?> input : declared(versionId)) {
            String name = String.valueOf(input.get("name"));
            if (!(result.get(name) instanceof String s)) {
                continue;
            }
            if ("boolean".equals(input.get("type"))) {
                result.put(name, Boolean.parseBoolean(s.trim()));
            } else if ("number".equals(input.get("type"))) {
                try {
                    result.put(name, new BigDecimal(s.trim()));
                } catch (NumberFormatException ignored) {
                    // 留原值，执行时报类型不对
                }
            }
        }
        return result;
    }

    private List<Map<?, ?>> declared(String versionId) {
        List<Map<?, ?>> result = new ArrayList<>();
        if (versionId == null) {
            return result;
        }
        versions.findById(versionId).ifPresent(version -> {
            try {
                for (var node : json.readValue(version.getDefinition(), WorkflowDefinition.class).nodes()) {
                    if (WorkflowDefinition.START.equals(node.type())
                            && node.config().get("inputs") instanceof List<?> inputs) {
                        inputs.forEach(i -> {
                            if (i instanceof Map<?, ?> m) {
                                result.add(m);
                            }
                        });
                    }
                }
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("线上版本内容损坏", e);
            }
        });
        return result;
    }
}
