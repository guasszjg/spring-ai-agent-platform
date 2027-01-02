package com.shimeta.workflow;

import com.shimeta.model.ChatRouteOptions;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.LlmGatewayService;
import com.shimeta.service.ResourceAuthorizationService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 节点自己选的知识库和模型通道：可选项、权限检查 */
@Component
public class WorkflowResources {

    public record KnowledgeOption(String id, String name, String provider) {
    }

    public record ModelOption(String id, String name, String defaultModel, List<String> models) {
    }

    private final KnowledgeBaseRepository knowledgeBases;

    /** 可调用的工作流和智能体 */
    public record Option(String id, String name, boolean online, String description, String tag) {
    }

    private WorkflowRecordRepository workflows;
    private com.shimeta.repository.AgentRepository agents;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setCallables(WorkflowRecordRepository workflows, com.shimeta.repository.AgentRepository agents) {
        this.workflows = workflows;
        this.agents = agents;
    }

    /** 子流程只能选自己名下的工作流 */
    public List<Option> workflowOptions(CurrentActor actor) {
        return workflows == null ? List.of() : workflows.findAll().stream()
                .filter(w -> actor.isSuperAdmin() || w.getOwnerId().equals(actor.getUserId()))
                .map(w -> new Option(w.getId(), w.getName(), WorkflowRecord.ONLINE.equals(w.getReleaseState()),
                        w.getDescription(), null))
                .toList();
    }

    public List<Option> agentOptions(CurrentActor actor) {
        return agents == null ? List.of() : agents.findAll().stream()
                .filter(a -> authorization.canRunAgent(actor, a))
                .map(a -> new Option(a.getId(), a.getName(), true, a.getDescription(), a.getCategory()))
                .toList();
    }
    private final ResourceAuthorizationService authorization;
    private final LlmGatewayService gateway;

    public WorkflowResources(KnowledgeBaseRepository knowledgeBases, ResourceAuthorizationService authorization,
                             LlmGatewayService gateway) {
        this.knowledgeBases = knowledgeBases;
        this.authorization = authorization;
        this.gateway = gateway;
    }

    public static List<String> knowledgeBaseIds(WorkflowDefinition.Node node) {
        if (!(node.config().get("knowledgeBaseIds") instanceof List<?> raw)) {
            return List.of();
        }
        return raw.stream().filter(o -> o instanceof String s && !s.isBlank()).map(String::valueOf).distinct().toList();
    }

    public List<KnowledgeOption> knowledgeOptions(CurrentActor actor) {
        return knowledgeBases.findAll().stream()
                .filter(kb -> !Boolean.FALSE.equals(kb.getEnabled()) && authorization.canUseKnowledgeBase(actor, kb))
                .map(kb -> new KnowledgeOption(kb.getId(), kb.getName(), kb.getProvider()))
                .toList();
    }

    public List<ModelOption> modelOptions() {
        return gateway.chatRouteOptions().channels().stream().filter(ChatRouteOptions.Channel::selectable)
                .map(c -> new ModelOption(c.id(), c.name(), c.defaultModel(), c.models()))
                .toList();
    }

    /** 运行时用：有一个不能用就抛异常，节点走「出错」 */
    public void requireKnowledgeBases(CurrentActor actor, List<String> ids) {
        authorization.checkRequestedKnowledgeBases(actor, ids);
    }

    /** 存草稿时不允许引用自己无权使用的知识库 */
    public void checkDraft(WorkflowDefinition def, CurrentActor actor) {
        if (def == null) {
            return;
        }
        List<String> ids = def.nodes().stream().flatMap(n -> knowledgeBaseIds(n).stream()).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        Set<String> usable = knowledgeBases.findAllById(ids).stream()
                .filter(kb -> authorization.canUseKnowledgeBase(actor, kb)).map(KnowledgeBase::getId)
                .collect(Collectors.toSet());
        // 报出具体是哪个节点，否则用户只能一个个点开找
        List<String> bad = def.nodes().stream().filter(n -> !usable.containsAll(knowledgeBaseIds(n)))
                .map(n -> (WorkflowDefinition.FAQ.equals(n.type()) ? "FAQ 匹配 "
                        : WorkflowDefinition.ENTITY.equals(n.type()) ? "实体查询 " : "知识检索 ") + n.id()).toList();
        if (!bad.isEmpty()) {
            throw new WorkflowException(HttpStatus.FORBIDDEN, "节点「" + String.join("」「", bad)
                    + "」选了已删除或无权使用的知识库，点开节点取消勾选");
        }
    }

    /** 发布和校验时的资源问题 */
    private com.shimeta.feature.FeatureGate featureGate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFeatureGate(com.shimeta.feature.FeatureGate featureGate) {
        this.featureGate = featureGate;
    }

    public List<WorkflowValidator.Issue> issues(WorkflowDefinition def, CurrentActor actor) {
        List<WorkflowValidator.Issue> issues = new ArrayList<>();
        if (def == null) {
            return issues;
        }
        Set<String> channels = null;
        for (WorkflowDefinition.Node n : def.nodes()) {
            if (WorkflowDefinition.SUBFLOW.equals(n.type()) && workflows != null
                    && n.config().get("workflowId") instanceof String target && !target.isBlank()
                    && workflowOptions(actor).stream().noneMatch(o -> o.id().equals(target) && o.online())) {
                issues.add(new WorkflowValidator.Issue(n.id(), "workflowId", "BAD_WORKFLOW", "选的工作流不存在、没上线或不是你的"));
            }
            if (WorkflowDefinition.AGENT.equals(n.type()) && agents != null
                    && n.config().get("agentId") instanceof String target && !target.isBlank()
                    && agentOptions(actor).stream().noneMatch(o -> o.id().equals(target))) {
                issues.add(new WorkflowValidator.Issue(n.id(), "agentId", "BAD_AGENT", "选的智能体不存在或无权使用"));
            }
            // 没开专业版：草稿能存，发布时拦下
            if (WorkflowDefinition.DEEP_RETRIEVE.equals(n.type())
                    && (featureGate == null || !featureGate.enabled(com.shimeta.feature.FeatureGate.DEEP_RETRIEVAL))) {
                issues.add(new WorkflowValidator.Issue(n.id(), "type", "PRO_FEATURE", "深度检索是专业版功能，还没有开通"));
            }
            if (WorkflowDefinition.FAQ.equals(n.type()) || WorkflowDefinition.RETRIEVE.equals(n.type())
                    || WorkflowDefinition.DEEP_RETRIEVE.equals(n.type()) || WorkflowDefinition.ENTITY.equals(n.type())) {
                List<String> ids = knowledgeBaseIds(n);
                if (ids.isEmpty()) {
                    issues.add(new WorkflowValidator.Issue(n.id(), "knowledgeBaseIds", "NO_KB", "请选择知识库"));
                    continue;
                }
                try {
                    requireKnowledgeBases(actor, ids);
                } catch (RuntimeException e) {
                    issues.add(new WorkflowValidator.Issue(n.id(), "knowledgeBaseIds", "BAD_KB", e.getMessage()));
                }
            } else if (WorkflowDefinition.LLM.equals(n.type()) || WorkflowDefinition.CLASSIFY.equals(n.type())
                    || WorkflowDefinition.EXTRACT.equals(n.type()) || WorkflowDefinition.REWRITE.equals(n.type())) {
                Object id = n.config().get("providerId");
                if (id instanceof String s && !s.isBlank()) {
                    if (channels == null) {
                        channels = modelOptions().stream().map(ModelOption::id).collect(Collectors.toSet());
                    }
                    if (!channels.contains(s)) {
                        issues.add(new WorkflowValidator.Issue(n.id(), "providerId", "BAD_MODEL", "选的模型通道不可用"));
                    }
                }
            }
        }
        return issues;
    }

    /** 节点配置里的直答门槛，没填返回空 */
    public static Double threshold(Map<String, Object> config) {
        return config.get("threshold") instanceof Number n && n.doubleValue() > 0 && n.doubleValue() <= 1
                ? n.doubleValue() : null;
    }
}
