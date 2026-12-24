package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.repository.AgentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Set;

/** 服务启动后，为开了「FAQ 优先直答」的智能体所用的知识库预先计算 FAQ 问题向量 */
@Component
public class FaqDirectPrewarmer {

    private static final Logger log = LoggerFactory.getLogger(FaqDirectPrewarmer.class);

    private final AgentRepository agentRepository;
    private final FaqDirectAnswerService faqDirectAnswerService;

    public FaqDirectPrewarmer(AgentRepository agentRepository, FaqDirectAnswerService faqDirectAnswerService) {
        this.agentRepository = agentRepository;
        this.faqDirectAnswerService = faqDirectAnswerService;
    }

    /** 问法变了之后：只有开了「FAQ 优先直答」的智能体用到这个知识库时才在后台补算，避免占用板端向量模型 */
    public void prewarmIfUsed(String knowledgeBaseId) {
        try {
            for (Agent agent : agentRepository.findAll()) {
                if (Boolean.TRUE.equals(agent.getFaqDirectAnswer()) && agent.getKnowledgeBaseIds() != null
                        && agent.getKnowledgeBaseIds().contains(knowledgeBaseId)) {
                    faqDirectAnswerService.prewarm(Set.of(knowledgeBaseId));
                    return;
                }
            }
        } catch (RuntimeException e) {
            log.warn("FAQ 直答补算跳过: {}", e.getMessage());
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        try {
            Set<String> kbIds = new LinkedHashSet<>();
            for (Agent agent : agentRepository.findAll()) {
                if (Boolean.TRUE.equals(agent.getFaqDirectAnswer()) && agent.getKnowledgeBaseIds() != null) {
                    kbIds.addAll(agent.getKnowledgeBaseIds());
                }
            }
            faqDirectAnswerService.prewarm(kbIds);
        } catch (RuntimeException e) {
            log.warn("FAQ 直答预计算跳过: {}", e.getMessage());
        }
    }
}
