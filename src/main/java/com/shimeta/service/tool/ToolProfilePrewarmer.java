package com.shimeta.service.tool;

import com.shimeta.model.Agent;
import com.shimeta.repository.AgentRepository;
import com.shimeta.service.AiChatService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 后台预计算智能加载智能体的工具画像向量：启动 1 分钟后一次，之后每 10 分钟补一次
 * （发布了新示例、MCP 重新发现了工具、换了向量模型都会在下一次补上，已缓存的不重算）。
 * 对话时就不用现算全部工具画像，首字更快。
 */
@Component
public class ToolProfilePrewarmer {

    private static final Logger log = LoggerFactory.getLogger(ToolProfilePrewarmer.class);

    private final AgentRepository agentRepository;
    private final AiChatService aiChatService;

    @Autowired
    public ToolProfilePrewarmer(AgentRepository agentRepository, @Lazy AiChatService aiChatService) {
        this.agentRepository = agentRepository;
        this.aiChatService = aiChatService;
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 600_000)
    public void warmAll() {
        int agents = 0;
        int texts = 0;
        for (Agent a : agentRepository.findAll()) {
            if (a.getToolLoading() == null || !ToolLoadingConfig.parse(a.getToolLoading()).auto()) {
                continue;
            }
            try {
                int n = aiChatService.warmToolProfiles(a);
                agents++;
                if (n > 0) {
                    texts += n;
                }
            } catch (RuntimeException e) {
                log.warn("智能体 {} 的工具画像预计算失败: {}", a.getId(), e.getMessage());
            }
        }
        if (texts > 0) {
            log.info("工具画像预计算：{} 个智能加载的智能体，新算 {} 条", agents, texts);
        }
    }

    /** 发布后马上补一次（不阻塞保存） */
    public void warmSoon(Agent agent) {
        if (agent == null || agent.getToolLoading() == null || !ToolLoadingConfig.parse(agent.getToolLoading()).auto()) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                aiChatService.warmToolProfiles(agent);
            } catch (RuntimeException e) {
                log.warn("智能体 {} 的工具画像预计算失败: {}", agent.getId(), e.getMessage());
            }
        }, "tool-profile-warm-" + agent.getId());
        t.setDaemon(true);
        t.start();
    }
}