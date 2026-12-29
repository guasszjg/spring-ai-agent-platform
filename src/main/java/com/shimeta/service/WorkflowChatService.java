package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.FaqDirectSettings;
import com.shimeta.security.CurrentActor;
import com.shimeta.workflow.WorkflowBinding;
import com.shimeta.workflow.WorkflowBindingRepository;
import com.shimeta.workflow.WorkflowDefinition;
import com.shimeta.workflow.WorkflowExecutor;
import com.shimeta.workflow.WorkflowException;
import com.shimeta.workflow.WorkflowVersion;
import com.shimeta.workflow.WorkflowVersionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 工作流和平台能力之间的适配：找线上版本，给执行器提供 FAQ、检索和模型调用。 */
@Service
public class WorkflowChatService {

    /** 绑定的线上版本 */
    public record Online(WorkflowDefinition definition, int version) {
    }

    private final WorkflowBindingRepository bindings;
    private final WorkflowVersionRepository versions;
    private final WorkflowExecutor executor;
    private final FaqDirectAnswerService faqs;
    private final KnowledgeBaseService knowledgeBases;
    private final AiChatService chat;
    private final AgentService agents;
    private final ResourceAuthorizationService authorization;
    private final ObjectMapper json = new ObjectMapper();

    @Autowired
    public WorkflowChatService(WorkflowBindingRepository bindings, WorkflowVersionRepository versions,
                               WorkflowExecutor executor, @Autowired(required = false) FaqDirectAnswerService faqs,
                               KnowledgeBaseService knowledgeBases, @Lazy AiChatService chat, AgentService agents,
                               ResourceAuthorizationService authorization) {
        this.bindings = bindings;
        this.versions = versions;
        this.executor = executor;
        this.faqs = faqs;
        this.knowledgeBases = knowledgeBases;
        this.chat = chat;
        this.agents = agents;
        this.authorization = authorization;
    }

    /** 没绑定返回空（普通智能体）；绑定了但版本读不到时直接失败，不悄悄走普通回答 */
    public Optional<Online> online(String agentId) {
        WorkflowBinding binding = bindings.findById(agentId).orElse(null);
        if (binding == null) {
            return Optional.empty();
        }
        WorkflowVersion version = versions.findById(binding.getOnlineVersionId())
                .orElseThrow(() -> new IllegalStateException("工作流版本不存在，请到工作流里重新绑定"));
        try {
            return Optional.of(new Online(json.readValue(version.getDefinition(), WorkflowDefinition.class),
                    version.getVersionNo()));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("工作流版本内容损坏", e);
        }
    }

    public WorkflowExecutor.Result run(WorkflowDefinition definition, String message, Map<String, Object> inputs,
                                       WorkflowExecutor.Services services, java.util.function.Consumer<String> sink) {
        return executor.execute(definition, message, inputs, services, sink);
    }

    /** 页面试运行：选了测试智能体时真实调用它的知识库和模型通道，不写会话、不计统计 */
    public WorkflowExecutor.Result debug(CurrentActor actor, WorkflowDefinition definition, String message,
                                         Map<String, Object> inputs, String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return executor.execute(definition, message, inputs);
        }
        Agent agent = agents.getById(agentId).orElse(null);
        if (agent == null || !authorization.canRunAgent(actor, agent)) {
            throw new WorkflowException(HttpStatus.FORBIDDEN, "权限不足：不能用这个智能体测试");
        }
        authorization.checkAgentKnowledgeBaseDependencies(agent);
        ChatRequest request = new ChatRequest();
        request.setAgentId(agentId);
        request.setMessage(message);
        return executor.execute(definition, message, inputs,
                services(agent, request, agent.getKnowledgeBaseIds(), null), null);
    }

    /** @param sink 调用方的推送出口；节点内部的模型调用要用它判断调用方是否断开 */
    public WorkflowExecutor.Services services(Agent agent, ChatRequest request, List<String> knowledgeBaseIds,
                                              AiChatService.StreamSink sink) {
        boolean noKnowledge = knowledgeBaseIds == null || knowledgeBaseIds.isEmpty();
        return new WorkflowExecutor.Services() {
            @Override
            public WorkflowExecutor.FaqResult faq(String query) {
                if (noKnowledge) {
                    return new WorkflowExecutor.FaqResult(null, "本轮不查知识库");
                }
                if (faqs == null) {
                    throw new IllegalStateException("FAQ 匹配不可用");
                }
                FaqDirectAnswerService.Outcome outcome = faqs.match(knowledgeBaseIds, query,
                        FaqDirectSettings.resolve(agent, null).threshold());
                if (!outcome.hit()) {
                    // 没能完整匹配（向量还在后台计算、向量调用失败等）和普通对话一样按没命中继续查知识库，不当成服务故障
                    return new WorkflowExecutor.FaqResult(null, outcome.reason());
                }
                FaqDirectAnswerService.Match m = outcome.match();
                return new WorkflowExecutor.FaqResult(new WorkflowExecutor.FaqAnswer(m.faq().getAnswer().strip(),
                        m.images(), m.videos(), m.faq().getId(), "命中「" + m.faq().getQuestion() + "」"), null);
            }

            @Override
            public WorkflowExecutor.Retrieved retrieve(String query) {
                if (noKnowledge) {
                    return new WorkflowExecutor.Retrieved(null, List.of(), List.of());
                }
                KnowledgeBaseService.RetrievalContext context = knowledgeBases.buildRetrieval(knowledgeBaseIds, query);
                if (context == null || context.noEvidence()) {
                    return new WorkflowExecutor.Retrieved(null, List.of(), List.of());
                }
                return new WorkflowExecutor.Retrieved(context.text(),
                        context.faqImages() == null ? List.of() : context.faqImages(),
                        context.faqVideos() == null ? List.of() : context.faqVideos());
            }

            @Override
            public WorkflowExecutor.Generation generate(WorkflowExecutor.LlmCall call) {
                return chat.generateForWorkflow(agent, request, call, sink);
            }
        };
    }
}