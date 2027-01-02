package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversation;
import com.shimeta.model.AgentDailyStat;
import com.shimeta.model.AgentMonitorStats;
import com.shimeta.model.AgentStatus;
import com.shimeta.model.DashboardStats;
import com.shimeta.model.PageResult;
import com.shimeta.config.ToolConfigSanitizer;
import com.shimeta.rag.KnowledgeSourcePolicy;
import com.shimeta.repository.AgentDailyStatRepository;
import com.shimeta.repository.AgentRepository;
import com.shimeta.security.CurrentActor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

@Service
@Transactional
public class AgentService {

    private static final DateTimeFormatter TREND_LABEL = DateTimeFormatter.ofPattern("M/d");

    private final AgentRepository agentRepository;
    private final AgentDailyStatRepository dailyStatRepository;
    private final AgentConversationService conversationService;
    private final ToolConfigSanitizer toolConfigSanitizer;
    private final AgentToolSecretService toolSecretService;
    private final ResourceAuthorizationService resourceAuthService;
    private final com.shimeta.repository.KnowledgeBaseRepository knowledgeBaseRepository;
    private final com.shimeta.repository.ResourceGrantRepository resourceGrantRepository;
    private final OwnerNameResolver ownerNameResolver;

    public AgentService(AgentRepository agentRepository,
                        AgentDailyStatRepository dailyStatRepository,
                        AgentConversationService conversationService,
                        ToolConfigSanitizer toolConfigSanitizer,
                        AgentToolSecretService toolSecretService,
                        ResourceAuthorizationService resourceAuthService,
                        com.shimeta.repository.KnowledgeBaseRepository knowledgeBaseRepository,
                        com.shimeta.repository.ResourceGrantRepository resourceGrantRepository,
                        OwnerNameResolver ownerNameResolver) {
        this.agentRepository = agentRepository;
        this.dailyStatRepository = dailyStatRepository;
        this.conversationService = conversationService;
        this.toolConfigSanitizer = toolConfigSanitizer;
        this.toolSecretService = toolSecretService;
        this.resourceAuthService = resourceAuthService;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.resourceGrantRepository = resourceGrantRepository;
        this.ownerNameResolver = ownerNameResolver;
    }

    private com.shimeta.assistant.AssistantUsageService assistantUsageService;

    private AgentPromptVersionService promptVersionService;

    /** 可选注入（setter 方式，避免改动已有构造器签名）：系统提示词版本管理。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPromptVersionService(AgentPromptVersionService promptVersionService) {
        this.promptVersionService = promptVersionService;
    }

    /** 可选注入（setter 方式，避免改动已有构造器签名）：概览页用量计入平台 AI 助手的 token。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAssistantUsageService(com.shimeta.assistant.AssistantUsageService assistantUsageService) {
        this.assistantUsageService = assistantUsageService;
    }

    @Transactional(readOnly = true)
    public PageResult<Agent> searchAgents(String keyword, String category, AgentStatus status, int page, int size) {
        return searchAgents(keyword, category, status, null, CurrentActor.get(), page, size);
    }

    @Transactional(readOnly = true)
    public PageResult<Agent> searchAgents(String keyword, String category, AgentStatus status, String scope, CurrentActor actor, int page, int size) {
        return searchAgents(keyword, category, status, scope, null, actor, page, size);
    }

    @Transactional(readOnly = true)
    public PageResult<Agent> searchAgents(String keyword, String category, AgentStatus status, String scope, String ownerId, CurrentActor actor, int page, int size) {
        List<Agent> all = agentRepository.findAll(Sort.by(Sort.Direction.DESC, "updatedAt"));
        Map<String, String> names = ownerNameResolver.usernames(
                all.stream().map(Agent::getOwnerId).collect(Collectors.toSet()));

        List<Agent> filtered = all.stream()
                .filter(a -> {
                    // 1. Role & Grant-based baseline accessibility
                    if (actor != null && !resourceAuthService.canViewAgent(actor, a)) {
                        return false;
                    }

                    // 2. Explicit scope tab filter (mine | system | shared | all)
                    if ("mine".equalsIgnoreCase(scope)) {
                        if (actor == null || actor.getUserId() == null || !actor.getUserId().equals(a.getOwnerId())) {
                            return false;
                        }
                    } else if ("system".equalsIgnoreCase(scope)) {
                        if (!Boolean.TRUE.equals(a.getIsSystem())) {
                            return false;
                        }
                    } else if ("shared".equalsIgnoreCase(scope)) {
                        boolean isSys = Boolean.TRUE.equals(a.getIsSystem());
                        boolean isMine = actor != null && actor.getUserId() != null && actor.getUserId().equals(a.getOwnerId());
                        if (isSys || isMine) {
                            return false;
                        }
                    }
                    if (!OwnerNameResolver.matchesOwner(a.getOwnerId(), ownerId)) {
                        return false;
                    }

                    // 3. Keyword search
                    if (keyword != null && !keyword.trim().isEmpty()) {
                        String kw = keyword.trim().toLowerCase();
                        boolean matchName = a.getName() != null && a.getName().toLowerCase().contains(kw);
                        boolean matchDesc = a.getDescription() != null && a.getDescription().toLowerCase().contains(kw);
                        boolean matchCode = a.getCode() != null && a.getCode().toLowerCase().contains(kw);
                        boolean matchTag = a.getTags() != null && a.getTags().stream().anyMatch(t -> t.toLowerCase().contains(kw));
                        String ownerName = a.getOwnerUsername();
                        if (ownerName == null || ownerName.isBlank()) {
                            ownerName = OwnerNameResolver.lookup(names, a.getOwnerId());
                        }
                        String ownerKw = kw.startsWith("@") ? kw.substring(1) : kw;
                        boolean matchOwner = ownerName != null && ownerName.toLowerCase().contains(ownerKw);
                        if (!matchName && !matchDesc && !matchCode && !matchTag && !matchOwner) {
                            return false;
                        }
                    }
                    if (category != null && !category.trim().isEmpty() && !"全部".equals(category.trim())) {
                        if (!category.trim().equalsIgnoreCase(a.getCategory())) {
                            return false;
                        }
                    }
                    if (status != null) {
                        if (a.getStatus() != status) {
                            return false;
                        }
                    }
                    return true;
                })
                .collect(Collectors.toList());

        int total = filtered.size();
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, size);
        int fromIndex = Math.min((safePage - 1) * safeSize, total);
        int toIndex = Math.min(fromIndex + safeSize, total);

        List<Agent> pageRecords = filtered.subList(fromIndex, toIndex);
        for (Agent agent : pageRecords) {
            if (agent.getOwnerUsername() == null || agent.getOwnerUsername().isBlank()) {
                agent.setOwnerUsername(OwnerNameResolver.lookup(names, agent.getOwnerId()));
            }
        }
        return new PageResult<>(pageRecords, total, safePage, safeSize);
    }

    @Transactional(readOnly = true)
    public Optional<Agent> getById(String id) {
        return getById(id, CurrentActor.get());
    }

    @Transactional(readOnly = true)
    public Optional<Agent> getById(String id, CurrentActor actor) {
        Optional<Agent> opt = agentRepository.findById(id);
        if (opt.isPresent() && actor != null && !resourceAuthService.canViewAgent(actor, opt.get())) {
            throw new IllegalStateException("权限不足：无权访问该智能体");
        }
        return opt;
    }

    private com.shimeta.skill.SkillService skillService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSkillService(com.shimeta.skill.SkillService skillService) {
        this.skillService = skillService;
    }

    private VerifiedModeGuard verifiedModeGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setVerifiedModeGuard(VerifiedModeGuard verifiedModeGuard) {
        this.verifiedModeGuard = verifiedModeGuard;
    }

    private void requireVerified(String primaryProviderId, String modelName) {
        if (verifiedModeGuard == null) {
            throw new IllegalArgumentException("不能使用深度检索：深度检索是专业版功能");
        }
        verifiedModeGuard.require(primaryProviderId, modelName);
    }

    /** 改之前先查：修订号对得上；新选深度检索、或深度检索下改了设置和模型时要能用。没动这些的保存不拦 */
    private void checkVerified(Agent existing, Agent update) {
        var policy = update.getVerifiedPolicy() == null ? null : update.getVerifiedPolicy().normalized();
        boolean policyChanged = policy != null && !policy.equals(existing.getVerifiedPolicy());
        if (policyChanged && !Objects.equals(revision(existing), revision(update))) {
            throw new VerifiedPolicyConflictException();
        }
        String before = Agent.normalizeKnowledgeMode(existing.getKnowledgeMode());
        String after = update.getKnowledgeMode() == null ? before : Agent.normalizeKnowledgeMode(update.getKnowledgeMode());
        if (!Agent.KNOWLEDGE_VERIFIED.equals(after)) {
            return;
        }
        String primary = update.getPrimaryProviderId() == null ? existing.getPrimaryProviderId() : blankToNull(update.getPrimaryProviderId());
        String model = update.getModelName() == null ? existing.getModelName() : update.getModelName();
        if (!Agent.KNOWLEDGE_VERIFIED.equals(before) || policyChanged
                || !Objects.equals(primary, existing.getPrimaryProviderId()) || !Objects.equals(model, existing.getModelName())) {
            requireVerified(primary, model);
        }
    }

    private static long revision(Agent agent) {
        return agent.getVerifiedPolicyRevision() == null ? 0 : agent.getVerifiedPolicyRevision();
    }

    public Agent requireManageable(String id, CurrentActor actor) {
        Agent agent = agentRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("智能体不存在: " + id));
        if (!resourceAuthService.canManageAgent(actor, agent)) {
            throw new IllegalStateException("权限不足：无法修改其他开发者的个人智能体");
        }
        return agent;
    }

    public Agent create(Agent agent) {
        return create(agent, CurrentActor.get());
    }

    public Agent create(Agent agent, CurrentActor actor) {
        if (actor != null && actor.isViewer()) {
            throw new IllegalStateException("只读观察员无权创建智能体资产");
        }
        if (agent.getKnowledgeBaseIds() != null) {
            validateKnowledgeBaseBindings(actor, agent.getKnowledgeBaseIds());
        }
        if (skillService != null) {
            agent.setSkillIds(skillService.validateBindings(actor, agent.getSkillIds()));
        }
        agent.setId(null);
        // Code 由系统生成，调用方传了也不用；创建后不再变化（开放接口可以用它指定智能体）
        agent.setCode(generateCode());
        if (actor != null) {
            agent.setOwnerId(actor.getUserId());
            agent.setOwnerUsername(actor.getUsername());
            if (!actor.isSuperAdmin()) {
                agent.setIsSystem(false);
            }
        } else {
            agent.setIsSystem(false);
        }
        agent.setToolsConfig(toolConfigSanitizer.sanitize(agent.getToolsConfig()));
        agent.setPromptVariables(com.shimeta.model.PromptVariable.normalizeList(agent.getPromptVariables()));
        agent.setMemoryTurns(agent.resolveMemoryTurns());
        agent.setMemoryCompression(Boolean.TRUE.equals(agent.getMemoryCompression()));
        // 新建一律关闭，只能在「访问入口 → API」里单独打开
        agent.setApiPromptOverride(false);
        agent.setVisionAnswer(false);
        agent.setFaqDirectAnswer(Boolean.TRUE.equals(agent.getFaqDirectAnswer()));
        agent.setFaqDirectSkipOnPrompt(Boolean.TRUE.equals(agent.getFaqDirectSkipOnPrompt()));
        agent.setFaqDirectMissMode(Agent.normalizeFaqMissMode(agent.getFaqDirectMissMode()));
        agent.setFaqDirectMissReply(agent.getFaqDirectMissReply() == null ? null : normalizeFaqMissReply(agent.getFaqDirectMissReply()));
        if (agent.getFaqDirectThreshold() != null) {
            agent.setFaqDirectThreshold(Agent.clampFaqDirectThreshold(agent.getFaqDirectThreshold()));
        }
        agent.setThinkingMode(Agent.normalizeThinkingMode(agent.getThinkingMode()));
        agent.setKnowledgeMode(Agent.normalizeKnowledgeMode(agent.getKnowledgeMode()));
        if (agent.getVerifiedPolicy() != null) {
            agent.setVerifiedPolicy(agent.getVerifiedPolicy().normalized());
        }
        agent.setVerifiedPolicyRevision(0L);
        if (Agent.KNOWLEDGE_VERIFIED.equals(agent.getKnowledgeMode())) {
            requireVerified(blankToNull(agent.getPrimaryProviderId()), agent.getModelName());
        }
        agent.setPrimaryProviderId(blankToNull(agent.getPrimaryProviderId()));
        agent.setFallbackProviderId(blankToNull(agent.getFallbackProviderId()));
        if (gatewayService != null && (agent.getPrimaryProviderId() != null || agent.getFallbackProviderId() != null)) {
            gatewayService.validateAgentChoice(agent.getPrimaryProviderId(), agent.getFallbackProviderId(), agent.getModelName());
        }
        Agent saved = agentRepository.save(agent);
        if (promptVersionService != null) {
            promptVersionService.recordCreated(saved, AgentPromptVersionService.SOURCE_CREATE, agent.getPromptChangeNote(), actor);
        }
        return saved;
    }

    private String generateCode() {
        String code;
        do {
            code = "agent_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        } while (agentRepository.existsByCode(code));
        return code;
    }

    public Agent update(String id, Agent agentUpdate) {
        return update(id, agentUpdate, CurrentActor.get());
    }

    public Agent update(String id, Agent agentUpdate, CurrentActor actor) {
        return update(id, agentUpdate, actor, AgentPromptVersionService.clientSource(agentUpdate.getPromptChangeSource()));
    }

    /**
     * @param promptSource 系统提示词变化时记录到版本中的来源；由服务端调用方决定（例如 AI 助手），
     *                     前端请求经 {@link AgentPromptVersionService#clientSource} 过滤后传入
     */
    public Agent update(String id, Agent agentUpdate, CurrentActor actor, String promptSource) {
        Agent existing = agentRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("智能体不存在: " + id));

        if (!resourceAuthService.canManageAgent(actor, existing)) {
            if (actor != null && Boolean.TRUE.equals(existing.getIsSystem())) {
                throw new IllegalStateException("系统公共预置资产受平台保护，仅超级管理员可直接修改。请点击「复制」创建您的专属智能体！");
            }
            throw new IllegalStateException("权限不足：无法修改其他开发者的个人智能体");
        }

        if (agentUpdate.getKnowledgeBaseIds() != null) {
            validateKnowledgeBaseBindings(actor, agentUpdate.getKnowledgeBaseIds());
        }
        List<String> skillIds = skillService != null && agentUpdate.getSkillIds() != null
                ? skillService.validateBindings(actor, agentUpdate.getSkillIds(), existing.getSkillIds()) : null;

        checkVerified(existing, agentUpdate);
        if (agentUpdate.getVerifiedPolicy() != null) {
            var policy = agentUpdate.getVerifiedPolicy().normalized();
            if (!policy.equals(existing.getVerifiedPolicy())) {
                existing.setVerifiedPolicy(policy);
                existing.setVerifiedPolicyRevision(revision(existing) + 1);
            }
        }

        if (agentUpdate.getName() != null) existing.setName(agentUpdate.getName());
        if (agentUpdate.getAvatar() != null) existing.setAvatar(agentUpdate.getAvatar());
        if (agentUpdate.getCategory() != null) existing.setCategory(agentUpdate.getCategory());
        if (agentUpdate.getDescription() != null) existing.setDescription(agentUpdate.getDescription());
        applyRouteChoice(existing, agentUpdate);
        if (agentUpdate.getModelName() != null) existing.setModelName(agentUpdate.getModelName());
        String promptBefore = existing.getSystemPrompt();
        if (agentUpdate.getSystemPrompt() != null) existing.setSystemPrompt(agentUpdate.getSystemPrompt());
        if (agentUpdate.getTemperature() != null) existing.setTemperature(agentUpdate.getTemperature());
        if (agentUpdate.getTopP() != null) existing.setTopP(agentUpdate.getTopP());
        if (agentUpdate.getMaxTokens() != null) existing.setMaxTokens(agentUpdate.getMaxTokens());
        if (agentUpdate.getMemoryTurns() != null) {
            existing.setMemoryTurns(Math.max(0, Math.min(Agent.MAX_MEMORY_TURNS, agentUpdate.getMemoryTurns())));
        }
        if (agentUpdate.getMemoryCompression() != null) {
            existing.setMemoryCompression(Boolean.TRUE.equals(agentUpdate.getMemoryCompression()));
        }
        if (agentUpdate.getThinkingMode() != null) {
            existing.setThinkingMode(Agent.normalizeThinkingMode(agentUpdate.getThinkingMode()));
        }
        if (agentUpdate.getKnowledgeMode() != null) {
            existing.setKnowledgeMode(Agent.normalizeKnowledgeMode(agentUpdate.getKnowledgeMode()));
        }
        if (agentUpdate.getFaqDirectAnswer() != null) {
            existing.setFaqDirectAnswer(Boolean.TRUE.equals(agentUpdate.getFaqDirectAnswer()));
        }
        if (agentUpdate.getFaqDirectThreshold() != null) {
            existing.setFaqDirectThreshold(Agent.clampFaqDirectThreshold(agentUpdate.getFaqDirectThreshold()));
        }
        if (agentUpdate.getFaqDirectSkipOnPrompt() != null) {
            existing.setFaqDirectSkipOnPrompt(Boolean.TRUE.equals(agentUpdate.getFaqDirectSkipOnPrompt()));
        }
        if (agentUpdate.getFaqDirectMissMode() != null) {
            existing.setFaqDirectMissMode(Agent.normalizeFaqMissMode(agentUpdate.getFaqDirectMissMode()));
        }
        if (agentUpdate.getFaqDirectMissReply() != null) {
            existing.setFaqDirectMissReply(normalizeFaqMissReply(agentUpdate.getFaqDirectMissReply()));
        }
        if (agentUpdate.getEntityAnswerMode() != null) {
            existing.setEntityAnswerMode(Agent.normalizeEntityAnswerMode(agentUpdate.getEntityAnswerMode()));
        }
        // 按需看图（M3）：调试页草稿随「发布上线」写入
        if (agentUpdate.getVisionAnswer() != null) {
            existing.setVisionAnswer(Boolean.TRUE.equals(agentUpdate.getVisionAnswer()));
        }
        if (agentUpdate.getVisionDailyLimit() != null) {
            existing.setVisionDailyLimit(Math.max(1, Math.min(100000, agentUpdate.getVisionDailyLimit())));
        }
        if (agentUpdate.getTags() != null) {
            existing.getTags().clear();
            existing.getTags().addAll(agentUpdate.getTags());
        }
        if (agentUpdate.getStatus() != null) existing.setStatus(agentUpdate.getStatus());
        if (agentUpdate.getToolsConfig() != null) {
            existing.setToolsConfig(toolConfigSanitizer.sanitize(agentUpdate.getToolsConfig()));
        }
        if (agentUpdate.getPromptVariables() != null) {
            existing.setPromptVariables(com.shimeta.model.PromptVariable.normalizeList(agentUpdate.getPromptVariables()));
        }
        if (agentUpdate.getKnowledgeBaseIds() != null) {
            existing.setKnowledgeBaseIds(new ArrayList<>(agentUpdate.getKnowledgeBaseIds()));
        }
        if (skillIds != null) {
            existing.setSkillIds(skillIds);
        }
        if (actor != null && actor.isSuperAdmin() && agentUpdate.getIsSystem() != null) {
            existing.setIsSystem(agentUpdate.getIsSystem());
        }

        Agent saved = agentRepository.save(existing);
        if (promptVersionService != null && agentUpdate.getSystemPrompt() != null) {
            promptVersionService.recordChange(saved.getId(), promptBefore, saved.getSystemPrompt(), promptSource,
                    agentUpdate.getPromptChangeNote(), actor);
        }
        return saved;
    }

    public boolean delete(String id) {
        return delete(id, CurrentActor.get());
    }

    public boolean delete(String id, CurrentActor actor) {
        Agent existing = agentRepository.findById(id).orElse(null);
        if (existing == null) {
            return false;
        }

        if (!resourceAuthService.canManageAgent(actor, existing)) {
            if (actor != null && Boolean.TRUE.equals(existing.getIsSystem())) {
                throw new IllegalStateException("系统公共预置资产受平台保护，仅超级管理员可删除");
            }
            throw new IllegalStateException("权限不足：无法删除其他开发者的个人智能体");
        }

        toolSecretService.clearForDeletedAgent(id);
        resourceGrantRepository.deleteByResourceTypeAndResourceId(ResourceAuthorizationService.TYPE_AGENT, id);
        agentRepository.deleteById(id);
        if (promptVersionService != null) {
            promptVersionService.deleteForAgent(id);
        }
        return true;
    }

    public Agent updateStatus(String id, AgentStatus status) {
        return updateStatus(id, status, CurrentActor.get());
    }

    public Agent updateStatus(String id, AgentStatus status, CurrentActor actor) {
        if (status == null) {
            throw new IllegalArgumentException("状态不能为空");
        }
        Agent existing = agentRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("智能体不存在: " + id));

        if (!resourceAuthService.canManageAgent(actor, existing)) {
            if (actor != null && Boolean.TRUE.equals(existing.getIsSystem())) {
                throw new IllegalStateException("系统公共预置资产受平台保护，仅超级管理员可启停，请复制为个人智能体后再调整运行状态");
            }
            throw new IllegalStateException("权限不足：无法启停其他开发者的个人智能体");
        }

        existing.setStatus(status);
        return agentRepository.save(existing);
    }

    /** 固定回答：去首尾空白，超过 500 字报错；传空字符串表示清空（使用默认话术） */
    static String normalizeFaqMissReply(String reply) {
        String s = reply.strip();
        if (s.length() > Agent.MAX_FAQ_MISS_REPLY_CHARS) {
            throw new IllegalArgumentException("FAQ 没命中时的固定回答最多 " + Agent.MAX_FAQ_MISS_REPLY_CHARS + " 字");
        }
        return s.isEmpty() ? null : s;
    }

    /** 打开 / 关闭「允许接口覆盖提示词」。只有能管理该智能体的人可以修改，普通的保存配置不会改动它。 */
    public Agent updateApiPromptOverride(String id, boolean enabled, CurrentActor actor) {
        Agent existing = agentRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("智能体不存在: " + id));
        if (!resourceAuthService.canManageAgent(actor, existing)) {
            throw new IllegalStateException("权限不足：只有智能体的管理者可以修改接口提示词覆盖设置");
        }
        existing.setApiPromptOverride(enabled);
        return agentRepository.save(existing);
    }

    /** 按需看图（M3）开关和每日上限：只有智能体的管理者能改 */
    public Agent updateVisionAnswer(String id, boolean enabled, Integer dailyLimit, CurrentActor actor) {
        Agent existing = agentRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("智能体不存在: " + id));
        if (!resourceAuthService.canManageAgent(actor, existing)) {
            throw new IllegalStateException("权限不足：只有智能体的管理者可以修改按需看图");
        }
        if (dailyLimit != null && (dailyLimit < 1 || dailyLimit > 100000)) {
            throw new IllegalArgumentException("每天最多看图次数在 1～100000 之间");
        }
        existing.setVisionAnswer(enabled);
        if (dailyLimit != null) {
            existing.setVisionDailyLimit(dailyLimit);
        }
        return agentRepository.save(existing);
    }

    public Agent copyAgent(String sourceId) {
        return copyAgent(sourceId, CurrentActor.get());
    }

    public Agent copyAgent(String sourceId, CurrentActor actor) {
        Agent source = agentRepository.findById(sourceId)
                .orElseThrow(() -> new IllegalArgumentException("未找到待复制的智能体: " + sourceId));

        if (!resourceAuthService.canCopyAgent(actor, source)) {
            throw new IllegalStateException("权限不足：无法复制该智能体");
        }

        Agent clone = new Agent();
        clone.setName(source.getName() != null ? source.getName() + " (副本)" : "未命名智能体 (副本)");
        clone.setCode(generateUniqueCopyCode(source.getCode()));
        clone.setAvatar(source.getAvatar());
        clone.setCategory(source.getCategory() != null ? source.getCategory() : "通用智能");
        clone.setDescription(source.getDescription());
        clone.setModelName(source.getModelName());
        clone.setSystemPrompt(source.getSystemPrompt());
        clone.setTemperature(source.getTemperature());
        clone.setTopP(source.getTopP());
        clone.setMaxTokens(source.getMaxTokens());
        clone.setMemoryTurns(source.resolveMemoryTurns());
        clone.setMemoryCompression(Boolean.TRUE.equals(source.getMemoryCompression()));
        clone.setFaqDirectAnswer(Boolean.TRUE.equals(source.getFaqDirectAnswer()));
        clone.setFaqDirectThreshold(source.getFaqDirectThreshold());
        clone.setFaqDirectSkipOnPrompt(Boolean.TRUE.equals(source.getFaqDirectSkipOnPrompt()));
        clone.setFaqDirectMissMode(Agent.normalizeFaqMissMode(source.getFaqDirectMissMode()));
        clone.setFaqDirectMissReply(source.getFaqDirectMissReply());
        clone.setVisionAnswer(Boolean.TRUE.equals(source.getVisionAnswer()));
        clone.setEntityAnswerMode(source.getEntityAnswerMode());
        clone.setVisionDailyLimit(source.getVisionDailyLimit());
        clone.setThinkingMode(Agent.normalizeThinkingMode(source.getThinkingMode()));
        clone.setKnowledgeMode(Agent.normalizeKnowledgeMode(source.getKnowledgeMode()));
        clone.setVerifiedPolicy(source.getVerifiedPolicy());
        clone.setVerifiedPolicyRevision(0L);
        if (Agent.KNOWLEDGE_VERIFIED.equals(clone.getKnowledgeMode())) {
            requireVerified(source.getPrimaryProviderId(), source.getModelName());
        }
        clone.setPrimaryProviderId(source.getPrimaryProviderId());
        clone.setFallbackProviderId(source.getFallbackProviderId());
        clone.setStatus(source.getStatus() != null ? source.getStatus() : AgentStatus.RUNNING);
        if (source.getTags() != null) {
            clone.setTags(new ArrayList<>(source.getTags()));
        }
        // 关键安全修复：脱敏清洗配置，绝不复制明文 API 密钥
        clone.setToolsConfig(toolConfigSanitizer.sanitize(source.getToolsConfig()));
        if (source.getPromptVariables() != null) {
            List<com.shimeta.model.PromptVariable> copiedVars = new ArrayList<>();
            for (com.shimeta.model.PromptVariable pv : source.getPromptVariables()) {
                if (pv != null) copiedVars.add(pv.copy());
            }
            clone.setPromptVariables(copiedVars);
        }

        // 关键安全修复：复制智能体时，仅保留新拥有者有权使用的知识库
        if (source.getKnowledgeBaseIds() != null) {
            List<String> validKbs = new ArrayList<>();
            for (String kbId : source.getKnowledgeBaseIds()) {
                if (kbId == null || kbId.isBlank()) continue;
                knowledgeBaseRepository.findById(kbId).ifPresent(kb -> {
                    if (resourceAuthService.canUseKnowledgeBase(actor, kb)) {
                        validKbs.add(kbId);
                    }
                });
            }
            clone.setKnowledgeBaseIds(validKbs);
        }
        if (skillService != null) {
            clone.setSkillIds(skillService.filterUsable(actor, source.getSkillIds()));
        }
        clone.setId(null);
        clone.setApiKey(null);
        clone.setCallCount(0L);
        clone.setAvgResponseTimeMs(0.0);

        if (actor != null) {
            clone.setOwnerId(actor.getUserId());
            clone.setOwnerUsername(actor.getUsername());
        }
        clone.setIsSystem(false);

        Agent saved = agentRepository.save(clone);
        if (promptVersionService != null) {
            promptVersionService.recordCreated(saved, AgentPromptVersionService.SOURCE_COPY,
                    "复制自「" + source.getName() + "」", actor);
        }

        // 关键安全修复：复制智能体绝不携带工具密钥！避免跨智能体密钥泄露
        // （已彻底移除 toolSecretService.copyForClonedAgent 调用）

        return saved;
    }

    private void validateKnowledgeBaseBindings(CurrentActor actor, List<String> kbIds) {
        if (kbIds == null || kbIds.isEmpty()) {
            return;
        }
        List<com.shimeta.model.KnowledgeBase> kbs = new ArrayList<>();
        for (String kbId : kbIds) {
            if (kbId == null || kbId.isBlank()) continue;
            boolean checkUse = actor != null && !actor.isSuperAdmin();
            com.shimeta.model.KnowledgeBase kb = knowledgeBaseRepository.findById(kbId).orElse(null);
            if (kb == null) {
                if (checkUse) {
                    throw new IllegalArgumentException("绑定的知识库不存在: " + kbId);
                }
                continue;
            }
            if (checkUse && !resourceAuthService.canUseKnowledgeBase(actor, kb)) {
                throw new IllegalStateException("权限不足：无权绑定未获得 USE 授权的知识库 [" + kb.getName() + "]");
            }
            kbs.add(kb);
        }
        KnowledgeSourcePolicy.requireSingleSource(kbs);
    }

    private String generateUniqueCopyCode(String sourceCode) {
        String base = (sourceCode != null && !sourceCode.isBlank()) ? sourceCode.trim() : "agent";
        if (base.length() > 80) {
            base = base.substring(0, 80);
        }
        String target = base + "_copy";
        if (!agentRepository.existsByCode(target)) {
            return target;
        }
        int idx = 1;
        while (agentRepository.existsByCode(base + "_copy_" + idx)) {
            idx++;
        }
        return base + "_copy_" + idx;
    }

    public void recordInvocation(String id, long latencyMs, long promptTokens, long completionTokens, boolean success,
                                 boolean failedOver, long cachedPromptTokens) {
        LocalDate today = LocalDate.now();
        AgentDailyStat stat = dailyStatRepository.findByAgentIdAndStatDate(id, today)
                .orElseGet(() -> {
                    AgentDailyStat created = new AgentDailyStat();
                    created.setId(id + "-" + today);
                    created.setAgentId(id);
                    created.setStatDate(today);
                    return created;
                });
        stat.setCallCount(stat.getCallCount() + 1);
        stat.setPromptTokens(stat.getPromptTokens() + Math.max(0, promptTokens));
        stat.setCompletionTokens(stat.getCompletionTokens() + Math.max(0, completionTokens));
        stat.setCachedPromptTokens(stat.getCachedPromptTokens() + Math.max(0, cachedPromptTokens));
        stat.setTotalLatencyMs(stat.getTotalLatencyMs() + Math.max(0, latencyMs));
        if (success) {
            stat.setSuccessCount(stat.getSuccessCount() + 1);
        }
        if (failedOver) {
            stat.setFailoverCount(stat.getFailoverCount() + 1);
        }
        dailyStatRepository.save(stat);

        agentRepository.findById(id).ifPresent(agent -> {
            long currentCalls = agent.getCallCount() == null ? 0L : agent.getCallCount();
            long newCalls = currentCalls + 1L;
            agent.setCallCount(newCalls);

            double currentAvg = agent.getAvgResponseTimeMs() == null ? 0.0 : agent.getAvgResponseTimeMs();
            double newAvg = Math.round(((currentAvg * currentCalls + Math.max(0, latencyMs)) / (double) newCalls) * 10.0) / 10.0;
            agent.setAvgResponseTimeMs(newAvg);

            agentRepository.save(agent);
        });
    }

    /**
     * 更新智能体的通道选择（调试页「发布上线」时带上）。字段不传不改；传空字符串改回跟随平台默认。
     * 只有选择发生变化时才校验通道是否可选：已发布的通道后来不可用了，不影响发布其它修改（对话时会自动改用平台默认）
     */
    private void applyRouteChoice(Agent existing, Agent update) {
        if (update.getPrimaryProviderId() == null && update.getFallbackProviderId() == null) {
            return;
        }
        String primary = update.getPrimaryProviderId() != null
                ? blankToNull(update.getPrimaryProviderId()) : existing.getPrimaryProviderId();
        String fallback = update.getFallbackProviderId() != null
                ? blankToNull(update.getFallbackProviderId()) : existing.getFallbackProviderId();
        String model = update.getModelName() != null ? update.getModelName() : existing.getModelName();
        boolean changed = !java.util.Objects.equals(primary, existing.getPrimaryProviderId())
                || !java.util.Objects.equals(fallback, existing.getFallbackProviderId())
                || (primary != null && !java.util.Objects.equals(model, existing.getModelName()));
        if (changed && gatewayService != null) {
            gatewayService.validateAgentChoice(primary, fallback, model);
        }
        existing.setPrimaryProviderId(primary);
        existing.setFallbackProviderId(fallback);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private LlmGatewayService gatewayService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setGatewayService(LlmGatewayService gatewayService) {
        this.gatewayService = gatewayService;
    }

    public void recordExecutedModel(String id, String model) {
        if (id == null || model == null || model.isBlank()) {
            return;
        }
        String executed = model.trim();
        agentRepository.findById(id).ifPresent(agent -> {
            if (executed.equals(agent.getModelName())) {
                return;
            }
            agent.setModelName(executed);
            agentRepository.save(agent);
        });
    }

    @Transactional(readOnly = true)
    public DashboardStats getDashboardStats() {
        return getDashboardStats("7days", CurrentActor.get());
    }

    @Transactional(readOnly = true)
    public DashboardStats getDashboardStats(String range) {
        return getDashboardStats(range, CurrentActor.get());
    }

    @Transactional(readOnly = true)
    public DashboardStats getDashboardStats(String range, CurrentActor actor) {
        int days = resolveRangeDays(range);
        LocalDate end = LocalDate.now();
        LocalDate start = end.minusDays(days - 1L);
        LocalDate prevEnd = start.minusDays(1);
        LocalDate prevStart = prevEnd.minusDays(days - 1L);

        List<Agent> all = agentRepository.findAll();
        List<Agent> accessible = agentsForDashboard(actor, all);
        Set<String> accessibleIds = accessible.stream().map(Agent::getId).collect(Collectors.toSet());

        Map<String, Agent> agentById = accessible.stream()
                .filter(a -> a.getId() != null)
                .collect(Collectors.toMap(Agent::getId, a -> a, (a, b) -> a));

        // 超管看全站：已删除智能体的用量也算（钱已经花了）。其他角色只能按现存智能体归属，删除后无法再归到本人
        boolean wholePlatform = actor != null && actor.isSuperAdmin();
        List<AgentDailyStat> current = dailyStatRepository.findByStatDateBetween(start, end).stream()
                .filter(row -> wholePlatform || accessibleIds.contains(row.getAgentId()))
                .collect(Collectors.toList());
        List<AgentDailyStat> previous = dailyStatRepository.findByStatDateBetween(prevStart, prevEnd).stream()
                .filter(row -> wholePlatform || accessibleIds.contains(row.getAgentId()))
                .collect(Collectors.toList());

        DashboardStats stats = new DashboardStats();
        stats.setTotalAgents(accessible.size());
        stats.setRunningAgents(accessible.stream().filter(a -> a.getStatus() == AgentStatus.RUNNING).count());
        stats.setIdleAgents(accessible.stream().filter(a -> a.getStatus() == AgentStatus.IDLE).count());
        stats.setDisabledAgents(accessible.stream().filter(a -> a.getStatus() == AgentStatus.DISABLED).count());

        long totalCalls = accessible.stream().mapToLong(a -> a.getCallCount() == null ? 0 : a.getCallCount()).sum();
        stats.setTotalCalls(totalCalls);

        long latencyCalls = accessible.stream().mapToLong(a -> a.getCallCount() == null ? 0 : a.getCallCount()).sum();
        double latencySum = accessible.stream()
                .filter(a -> a.getCallCount() != null && a.getCallCount() > 0)
                .mapToDouble(a -> (a.getAvgResponseTimeMs() == null ? 0.0 : a.getAvgResponseTimeMs()) * a.getCallCount())
                .sum();
        double avgLatency = latencyCalls == 0 ? 0.0 : latencySum / latencyCalls;
        stats.setAvgResponseTimeMs(Math.round(avgLatency * 10.0) / 10.0);

        long successCount = current.stream().mapToLong(AgentDailyStat::getSuccessCount).sum();
        long successCalls = current.stream().mapToLong(AgentDailyStat::getCallCount).sum();
        double successRate = successCalls == 0 ? 0.0 : Math.round(successCount * 1000.0 / successCalls) / 10.0;
        stats.setSuccessRate(successRate);

        Map<String, Long> categoryCount = accessible.stream()
                .collect(Collectors.groupingBy(a -> a.getCategory() == null ? "其它" : a.getCategory(), Collectors.counting()));
        stats.setCategoryDistribution(categoryCount);

        stats.setPeriodCalls(successCalls);
        stats.setFailoverCount(current.stream().mapToLong(AgentDailyStat::getFailoverCount).sum());
        stats.setDeletedAgentTokens(current.stream()
                .filter(row -> !accessibleIds.contains(row.getAgentId()))
                .mapToLong(row -> row.getPromptTokens() + row.getCompletionTokens())
                .sum());

        // 平台 AI 助手的 token 计入同一口径（范围同样是超管看全站、其余看本人）
        var assistantUsage = assistantUsageService != null
                ? assistantUsageService.usage(actor, start, end)
                : new com.shimeta.assistant.AssistantUsageService.Usage();
        stats.setAssistantPromptTokens(assistantUsage.getPromptTokens());
        stats.setAssistantCompletionTokens(assistantUsage.getCompletionTokens());

        long promptTokens = current.stream().mapToLong(AgentDailyStat::getPromptTokens).sum()
                + assistantUsage.getPromptTokens();
        long completionTokens = current.stream().mapToLong(AgentDailyStat::getCompletionTokens).sum()
                + assistantUsage.getCompletionTokens();
        stats.setPromptTokens(promptTokens);
        stats.setCompletionTokens(completionTokens);
        long totalTokens = promptTokens + completionTokens;
        Map<String, Long> modelTokensRaw = new LinkedHashMap<>(conversationService.tokenUsageByModel(null, wholePlatform ? null : accessibleIds, start, end));
        assistantUsage.getTokensByModel().forEach((model, tokens) -> modelTokensRaw.merge(model, tokens, Long::sum));
        Map<String, Long> modelTokens = sortMapDesc(modelTokensRaw);
        stats.setModelDistribution(modelTokens);

        Map<String, Long> agentCallsByModel = conversationService.callCountByModel(null, wholePlatform ? null : accessibleIds, start, end);
        Map<String, Long> modelCallsRaw = new LinkedHashMap<>(agentCallsByModel != null ? agentCallsByModel : Map.of());
        assistantUsage.getCallsByModel().forEach((model, calls) -> modelCallsRaw.merge(model, calls, Long::sum));
        stats.setModelCallDistribution(sortMapDesc(modelCallsRaw));

        stats.setEstimatedCostCny(LlmPriceCatalog.estimateCny(modelTokens, promptTokens, completionTokens));

        long prevTokens = previous.stream()
                .mapToLong(s -> s.getPromptTokens() + s.getCompletionTokens())
                .sum();
        if (assistantUsageService != null) {
            prevTokens += assistantUsageService.usage(actor, prevStart, prevEnd).getTotalTokens();
        }
        double change = prevTokens == 0 ? 0.0 : (totalTokens - prevTokens) * 100.0 / prevTokens;
        stats.setTokenChangePercent(Math.round(change * 10.0) / 10.0);

        Map<LocalDate, long[]> byDay = new TreeMap<>();
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            byDay.put(d, new long[]{0L, 0L});
        }
        for (AgentDailyStat row : current) {
            long[] bucket = byDay.computeIfAbsent(row.getStatDate(), k -> new long[]{0L, 0L});
            bucket[0] += row.getPromptTokens();
            bucket[1] += row.getCompletionTokens();
        }
        assistantUsage.getByDay().forEach((day, values) -> {
            long[] bucket = byDay.computeIfAbsent(day, k -> new long[]{0L, 0L});
            bucket[0] += values[0];
            bucket[1] += values[1];
        });
        List<DashboardStats.TrendPoint> trend = new ArrayList<>();
        byDay.forEach((date, values) ->
                trend.add(new DashboardStats.TrendPoint(date.format(TREND_LABEL), values[0], values[1])));
        stats.setTokenTrend(trend);

        Map<String, long[]> rankAgg = new HashMap<>();
        for (AgentDailyStat row : current) {
            if (!agentById.containsKey(row.getAgentId()) || row.getCallCount() <= 0) {
                continue;
            }
            long[] agg = rankAgg.computeIfAbsent(row.getAgentId(), k -> new long[]{0L, 0L});
            agg[0] += row.getCallCount();
            agg[1] += row.getPromptTokens() + row.getCompletionTokens();
        }
        Map<String, String> latestModels = conversationService.latestModelByAgent(accessibleIds);
        List<DashboardStats.RankingItem> ranking = rankAgg.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0]))
                .limit(4)
                .map(entry -> {
                    Agent agent = agentById.get(entry.getKey());
                    DashboardStats.RankingItem item = new DashboardStats.RankingItem();
                    item.setAvatar(agent != null && agent.getAvatar() != null ? agent.getAvatar() : "🤖");
                    item.setName(agent != null ? agent.getName() : entry.getKey());
                    item.setModel(resolveRankingModel(entry.getKey(), agent, latestModels));
                    item.setCalls(entry.getValue()[0]);
                    item.setTokens(entry.getValue()[1]);
                    return item;
                })
                .collect(Collectors.toList());
        for (int i = 0; i < ranking.size(); i++) {
            ranking.get(i).setRank(i + 1);
        }
        stats.setRanking(ranking);

        Map<String, long[]> latencyAgg = new LinkedHashMap<>();
        for (AgentDailyStat row : current) {
            Agent agent = agentById.get(row.getAgentId());
            if (agent == null) {
                continue;
            }
            String category = agent.getCategory() != null ? agent.getCategory() : "其它";
            long[] agg = latencyAgg.computeIfAbsent(category, k -> new long[]{0L, 0L});
            agg[0] += row.getTotalLatencyMs();
            agg[1] += row.getCallCount();
        }
        List<DashboardStats.CategoryLatency> latencies = latencyAgg.entrySet().stream()
                .map(entry -> {
                    long calls = entry.getValue()[1];
                    double avg = calls == 0 ? 0 : Math.round(entry.getValue()[0] * 10.0 / calls) / 10.0;
                    return new DashboardStats.CategoryLatency(entry.getKey(), avg);
                })
                .collect(Collectors.toList());
        stats.setLatencyByCategory(latencies);

        return stats;
    }

    @Transactional(readOnly = true)
    public AgentMonitorStats getAgentMonitor(String agentId, String range) {
        return getAgentMonitor(agentId, range, CurrentActor.get());
    }

    @Transactional(readOnly = true)
    public AgentMonitorStats getAgentMonitor(String agentId, String range, CurrentActor actor) {
        Agent agent = agentRepository.findById(agentId)
                .orElseThrow(() -> new IllegalArgumentException("智能体不存在: " + agentId));
        if (actor != null && !resourceAuthService.canViewAgent(actor, agent)) {
            throw new IllegalStateException("权限不足：无权查看该智能体的监控数据");
        }
        LocalDate[] bounds = TimeRange.resolve(range);
        LocalDate end = bounds[1] != null ? bounds[1] : LocalDate.now();
        boolean allTime = bounds[0] == null;
        LocalDate start = allTime ? null : bounds[0];

        List<AgentDailyStat> current = allTime
                ? dailyStatRepository.findByAgentId(agentId)
                : dailyStatRepository.findByAgentIdAndStatDateBetween(agentId, start, end);

        List<AgentDailyStat> previous = List.of();
        if (!allTime && start != null) {
            long span = java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1;
            LocalDate prevEnd = start.minusDays(1);
            LocalDate prevStart = prevEnd.minusDays(span - 1);
            previous = dailyStatRepository.findByAgentIdAndStatDateBetween(agentId, prevStart, prevEnd);
        }

        AgentMonitorStats stats = new AgentMonitorStats();
        long promptTokens = current.stream().mapToLong(AgentDailyStat::getPromptTokens).sum();
        long completionTokens = current.stream().mapToLong(AgentDailyStat::getCompletionTokens).sum();
        long totalTokens = promptTokens + completionTokens;
        stats.setPromptTokens(promptTokens);
        stats.setCompletionTokens(completionTokens);
        stats.setTotalTokens(totalTokens);
        stats.setEstimatedCostCny(LlmPriceCatalog.estimateCny(
                conversationService.tokenUsageByModel(agentId, start, end), promptTokens, completionTokens));

        long prevTokens = previous.stream()
                .mapToLong(s -> s.getPromptTokens() + s.getCompletionTokens())
                .sum();
        double change = prevTokens == 0 ? 0.0 : (totalTokens - prevTokens) * 100.0 / prevTokens;
        stats.setTokenChangePercent(Math.round(change * 10.0) / 10.0);

        long calls = current.stream().mapToLong(AgentDailyStat::getCallCount).sum();
        long latencySum = current.stream().mapToLong(AgentDailyStat::getTotalLatencyMs).sum();
        stats.setCallCount(calls);
        stats.setFailoverCount(current.stream().mapToLong(AgentDailyStat::getFailoverCount).sum());
        stats.setAvgResponseTimeMs(calls == 0 ? 0 : Math.round(latencySum * 10.0 / calls) / 10.0);
        stats.setCachedPromptTokens(current.stream().mapToLong(AgentDailyStat::getCachedPromptTokens).sum());

        List<AgentConversation> sessions = conversationService.listInRange(agentId, range);
        stats.setSessionCount(sessions.size());
        stats.setMessageCount(sessions.stream().mapToLong(AgentConversation::getMessageCount).sum());

        LocalDate trendStart = start;
        if (allTime) {
            trendStart = current.stream()
                    .map(AgentDailyStat::getStatDate)
                    .min(LocalDate::compareTo)
                    .orElse(end.minusDays(6));
        }
        Map<LocalDate, long[]> byDay = new TreeMap<>();
        for (LocalDate d = trendStart; !d.isAfter(end); d = d.plusDays(1)) {
            byDay.put(d, new long[]{0L, 0L});
        }
        for (AgentDailyStat row : current) {
            long[] bucket = byDay.computeIfAbsent(row.getStatDate(), k -> new long[]{0L, 0L});
            bucket[0] += row.getPromptTokens();
            bucket[1] += row.getCompletionTokens();
        }
        List<DashboardStats.TrendPoint> trend = new ArrayList<>();
        byDay.forEach((date, values) ->
                trend.add(new DashboardStats.TrendPoint(date.format(TREND_LABEL), values[0], values[1])));
        stats.setTokenTrend(trend);
        return stats;
    }

    /**
     * 主页用量看板：超管看全站；开发者/观察员只看自己名下智能体，不含平台公共资产。
     */
    private static List<Agent> agentsForDashboard(CurrentActor actor, List<Agent> all) {
        if (all == null || all.isEmpty()) {
            return List.of();
        }
        if (actor == null) {
            return List.of();
        }
        if (actor.isSuperAdmin()) {
            return all;
        }
        String userId = actor.getUserId();
        if (userId == null || userId.isBlank()) {
            return List.of();
        }
        return all.stream()
                .filter(a -> userId.equals(a.getOwnerId()))
                .collect(Collectors.toList());
    }

    private static String resolveRankingModel(String agentId, Agent agent, Map<String, String> latestModels) {
        String used = latestModels.get(agentId);
        if (used != null && !used.isBlank()) {
            return used;
        }
        if (agent != null && agent.getModelName() != null && !agent.getModelName().isBlank()) {
            return agent.getModelName();
        }
        return "未指定";
    }

    private static Map<String, Long> sortMapDesc(Map<String, Long> source) {
        if (source == null || source.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, Long> sorted = new LinkedHashMap<>();
        source.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry.comparingByKey()))
                .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return sorted;
    }

    private int resolveRangeDays(String range) {
        if ("today".equalsIgnoreCase(range)) {
            return 1;
        }
        if ("30days".equalsIgnoreCase(range)) {
            return 30;
        }
        return 7;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> getPresetTemplates() {
        List<Map<String, Object>> templates = new ArrayList<>();

        templates.add(Map.of(
                "name", "代码审计与重构专家",
                "avatar", "💻",
                "category", "代码研发",
                "modelName", "gpt-4o",
                "description", "专注于识别代码坏味道、潜在漏洞、并发竞态并提供重构改进建议。",
                "systemPrompt", "你是一名资深代码审计与架构师。分析用户提交的代码，识别潜在 Bug、安全性漏洞、性能瓶颈及不符合 SOLID 原则的地方，并给出重构后的标准代码与详细解释。",
                "temperature", 0.2,
                "tags", List.of("代码审计", "重构", "安全规范")
        ));

        templates.add(Map.of(
                "name", "智能技术文档撰写者",
                "avatar", "📚",
                "category", "内容创作",
                "modelName", "gpt-4o-mini",
                "description", "根据接口代码或系统架构设计，自动生成高质量的 Markdown 技术文档与 API 说明。",
                "systemPrompt", "你是一名顶级技术作家（Technical Writer）。擅长使用清晰、严谨且易于阅读的 Markdown 格式撰写 API 规范、架构设计说明、系统部署手册等技术文档。",
                "temperature", 0.4,
                "tags", List.of("技术文档", "API手册", "Markdown")
        ));

        templates.add(Map.of(
                "name", "数据分析与 BI 洞察助手",
                "avatar", "📊",
                "category", "数据分析",
                "modelName", "deepseek-flash",
                "description", "对业务数据进行多维度下钻分析，提取核心指标变化原因与商业决策建议。",
                "systemPrompt", "你是一名资深商业数据分析师(BI)。请根据用户提供的数据集或业务指标，给出多维度统计分析、异常值检测、趋势预测及切实可行的商业优化策略。",
                "temperature", 0.3,
                "tags", List.of("数据分析", "BI", "商业洞察")
        ));

        return templates;
    }
}
