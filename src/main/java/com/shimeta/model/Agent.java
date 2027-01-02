package com.shimeta.model;

import com.shimeta.config.PromptVariableListJsonConverter;
import com.shimeta.config.StringListJsonConverter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "agents")
@JsonIgnoreProperties({"hibernateLazyInitializer", "handler"})
public class Agent {
    @Id
    @Column(length = 64)
    private String id;
    @Column(nullable = false, length = 200)
    private String name;
    @Column(unique = true, length = 100)
    private String code;
    @Column(length = 64)
    private String avatar;
    @Column(length = 64)
    private String category;
    @Column(columnDefinition = "TEXT")
    private String description;
    @Column(length = 100)
    private String modelName;
    @Column(columnDefinition = "TEXT")
    private String systemPrompt;
    private Double temperature;
    private Double topP;
    private Integer maxTokens;
    /** 上下文记忆轮数：每次对话带上最近 N 轮问答，0 = 关闭记忆 */
    @Column(name = "memory_turns")
    private Integer memoryTurns = DEFAULT_MEMORY_TURNS;
    /** 超长对话自动记忆压缩：开启后超出记忆轮数的早期对话在后台异步浓缩为摘要，默认关闭；null 表示更新请求未修改 */
    @Column(name = "memory_compression")
    private Boolean memoryCompression;
    /** 是否允许开放接口在对话请求里用 system_prompt 覆盖本智能体的提示词，默认关闭；只能通过专用接口修改 */
    @Column(name = "api_prompt_override")
    private Boolean apiPromptOverride;
    /** 按需看图（M3，V84）：要看图才答得出的问题，把资料里的原图交给图片理解模型回答；默认关，只能通过专用接口改 */
    @Column(name = "vision_answer")
    private Boolean visionAnswer;
    /** 按需看图每天最多几次（超过后只用文字回答），默认 200 */
    @Column(name = "vision_daily_limit")
    private Integer visionDailyLimit;
    /** 「有哪些 / 多少家」的回答方式（V88）：MODEL 模型整理（为空同此）、AUTO 自动、DIRECT 平台直接回答 */
    @Column(name = "entity_answer_mode", length = 16)
    private String entityAnswerMode;
    /** FAQ 优先直答：问题与知识库 FAQ 匹配得足够准时直接返回 FAQ 标准答案，不调用模型；默认关闭，null 表示更新请求未修改 */
    @Column(name = "faq_direct_answer")
    private Boolean faqDirectAnswer;
    /** FAQ 直答的向量相似度门槛（0.80~0.99），null 用默认 0.92 */
    @Column(name = "faq_direct_threshold")
    private Double faqDirectThreshold;
    /** 请求传了 system_prompt 时不直答，默认 false（仍直答） */
    @Column(name = "faq_direct_skip_on_prompt")
    private Boolean faqDirectSkipOnPrompt;
    /** FAQ 直答没命中时：FALLBACK 交给模型（默认）/ FIXED 返回固定回答；null 表示更新请求未修改 */
    @Column(name = "faq_direct_miss_mode", length = 16)
    private String faqDirectMissMode;
    /** 没命中时的固定回答，最多 500 字；为空时用默认话术 */
    @Column(name = "faq_direct_miss_reply", columnDefinition = "TEXT")
    private String faqDirectMissReply;
    /** 思考模式：AUTO 跟随模型默认 / ON 开启 / OFF 关闭 */
    @Column(name = "thinking_mode", length = 8)
    private String thinkingMode = DEFAULT_THINKING_MODE;
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "agent_tags", joinColumns = @JoinColumn(name = "agent_id"))
    @Column(name = "tag", length = 64)
    private List<String> tags = new ArrayList<>();
    @Enumerated(EnumType.STRING)
    @Column(length = 32)
    private AgentStatus status;
    private Long callCount;
    private Double avgResponseTimeMs;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    @Column(columnDefinition = "TEXT")
    private String toolsConfig;
    /**
     * 自定义提示词变量列表，支持在系统提示词或开场白中通过 {{key}} 引用。
     * 默认为 null：更新请求未带该字段时不改动已保存的变量定义
     */
    @Convert(converter = PromptVariableListJsonConverter.class)
    @Column(name = "prompt_variables", columnDefinition = "TEXT")
    private List<PromptVariable> promptVariables;
    @Convert(converter = StringListJsonConverter.class)
    @Column(name = "knowledge_base_ids", columnDefinition = "TEXT")
    private List<String> knowledgeBaseIds = new ArrayList<>();
    /**
     * 关联的技能（Skill），对话时只把名称和适用场景放进系统提示，模型需要时再加载完整步骤。
     * 默认为空（null）：更新请求没带这个字段时不改动已关联的技能
     */
    @Convert(converter = StringListJsonConverter.class)
    @Column(name = "skill_ids", columnDefinition = "TEXT")
    private List<String> skillIds;
    /**
     * 使用知识库的方式：PRE_RETRIEVE 先检索后回答 / AGENTIC 模型自主检索（通过 search_knowledge 工具）。
     * 默认为空，按先检索后回答处理；更新请求没带这个字段时不改动
     */
    @Column(name = "knowledge_mode", length = 16)
    private String knowledgeMode;
    @Convert(converter = com.shimeta.config.VerifiedPolicyJsonConverter.class)
    @Column(name = "verified_policy", columnDefinition = "TEXT")
    private com.shimeta.rag.deep.VerifiedPolicy verifiedPolicy;
    /** 深度检索设置的修订号：保存时对不上返回 409 */
    @Column(name = "verified_policy_revision")
    private Long verifiedPolicyRevision;
    /**
     * 智能体自选的主通道（模型网关通道 ID），配合 modelName 指定模型；为空时跟随平台默认路由。
     * 更新请求里传空字符串表示改回跟随平台默认，不传则不改动
     */
    @Column(name = "primary_provider_id", length = 64)
    private String primaryProviderId;
    /** 智能体自选的备用通道；为空时跟随平台的降级设置。更新规则同 primaryProviderId */
    @Column(name = "fallback_provider_id", length = 64)
    private String fallbackProviderId;
    /** 已废弃：早期按智能体生成的明文 Key。V23 起清空且不再生成，开放调用一律使用「开放凭证」（只存哈希）。保留字段仅为兼容旧库结构 */
    @Column(unique = true, length = 128)
    private String apiKey;
    @Column(name = "owner_id", length = 64)
    private String ownerId;
    @Column(name = "owner_username", length = 64)
    private String ownerUsername;
    @Column(name = "is_system")
    private Boolean isSystem = false;

    /** 更新请求中可选的提示词版本说明（只写入版本记录，不入库到智能体表，也不出现在响应中） */
    @Transient
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String promptChangeNote;

    /** 更新请求中可选的提示词变更来源：PUBLISH 调试台发布 / EDIT 编辑 / ROLLBACK 回滚 */
    @Transient
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String promptChangeSource;

    public String getPromptChangeNote() {
        return promptChangeNote;
    }

    public void setPromptChangeNote(String promptChangeNote) {
        this.promptChangeNote = promptChangeNote;
    }

    public String getPromptChangeSource() {
        return promptChangeSource;
    }

    public void setPromptChangeSource(String promptChangeSource) {
        this.promptChangeSource = promptChangeSource;
    }

    public Agent() {
        this.createdAt = LocalDateTime.now();
        this.updatedAt = LocalDateTime.now();
        this.status = AgentStatus.RUNNING;
        this.callCount = 0L;
        this.avgResponseTimeMs = 0.0;
        this.temperature = 0.7;
        this.topP = 0.9;
        this.maxTokens = 2048;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getAvatar() {
        return avatar;
    }

    public void setAvatar(String avatar) {
        this.avatar = avatar;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getModelName() {
        return modelName;
    }

    public void setModelName(String modelName) {
        this.modelName = modelName;
    }

    public String getSystemPrompt() {
        return systemPrompt;
    }

    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }

    public Double getTemperature() {
        return temperature;
    }

    public void setTemperature(Double temperature) {
        this.temperature = temperature;
    }

    public Double getTopP() {
        return topP;
    }

    public void setTopP(Double topP) {
        this.topP = topP;
    }

    public Integer getMaxTokens() {
        return maxTokens;
    }

    public static final int DEFAULT_MEMORY_TURNS = 0;
    public static final String THINKING_AUTO = "AUTO";
    public static final String THINKING_ON = "ON";
    public static final String THINKING_OFF = "OFF";
    /** 新建智能体默认关闭思考：首字更快、更省 token；需要时再在智能体设置里开启 */
    public static final String DEFAULT_THINKING_MODE = THINKING_OFF;

    public String getThinkingMode() {
        return thinkingMode;
    }

    public void setThinkingMode(String thinkingMode) {
        this.thinkingMode = thinkingMode;
    }

    /** 规范化思考模式：大小写不敏感，空值取默认（关闭），其他取值拒绝 */
    public static String normalizeThinkingMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return DEFAULT_THINKING_MODE;
        }
        String upper = mode.trim().toUpperCase(java.util.Locale.ROOT);
        if (!THINKING_AUTO.equals(upper) && !THINKING_ON.equals(upper) && !THINKING_OFF.equals(upper)) {
            throw new IllegalArgumentException("思考模式只能是 AUTO（跟随模型默认）、ON（开启）或 OFF（关闭）");
        }
        return upper;
    }

    /** 发给模型的思考参数：null 表示不传，由模型按默认行为决定 */
    public Boolean resolveThinking() {
        String mode = thinkingMode == null ? DEFAULT_THINKING_MODE : thinkingMode.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (mode) {
            case THINKING_ON -> Boolean.TRUE;
            case THINKING_OFF -> Boolean.FALSE;
            default -> null;
        };
    }
    public static final int MAX_MEMORY_TURNS = 10;

    public Integer getMemoryTurns() {
        return memoryTurns;
    }

    public void setMemoryTurns(Integer memoryTurns) {
        this.memoryTurns = memoryTurns;
    }

    /** 实际生效的记忆轮数：未设置时用默认值，超出范围时截到 0～{@value #MAX_MEMORY_TURNS} */
    public int resolveMemoryTurns() {
        if (memoryTurns == null) {
            return DEFAULT_MEMORY_TURNS;
        }
        return Math.max(0, Math.min(MAX_MEMORY_TURNS, memoryTurns));
    }

    public Boolean getMemoryCompression() {
        return memoryCompression;
    }

    public void setMemoryCompression(Boolean memoryCompression) {
        this.memoryCompression = memoryCompression;
    }

    /** 仅在开启上下文记忆（memoryTurns > 0）且打开记忆压缩开关时生效 */
    public boolean isMemoryCompressionEnabled() {
        return Boolean.TRUE.equals(memoryCompression) && resolveMemoryTurns() > 0;
    }
    public Boolean getApiPromptOverride() {
        return apiPromptOverride;
    }
    public void setApiPromptOverride(Boolean apiPromptOverride) {
        this.apiPromptOverride = apiPromptOverride;
    }
    public Boolean getVisionAnswer() { return visionAnswer; }
    public void setVisionAnswer(Boolean visionAnswer) { this.visionAnswer = visionAnswer; }
    public Integer getVisionDailyLimit() { return visionDailyLimit; }
    public String getEntityAnswerMode() { return entityAnswerMode; }
    public void setEntityAnswerMode(String entityAnswerMode) { this.entityAnswerMode = entityAnswerMode; }

    public static final String ENTITY_MODEL = "MODEL";
    public static final String ENTITY_AUTO = "AUTO";
    public static final String ENTITY_DIRECT = "DIRECT";

    /** 回答方式写法统一；不认识的、空的都按 MODEL（老智能体保持原行为） */
    public static String normalizeEntityAnswerMode(String raw) {
        String m = raw == null ? "" : raw.strip().toUpperCase(java.util.Locale.ROOT);
        return ENTITY_AUTO.equals(m) || ENTITY_DIRECT.equals(m) ? m : ENTITY_MODEL;
    }
    public void setVisionDailyLimit(Integer visionDailyLimit) { this.visionDailyLimit = visionDailyLimit; }

    public boolean isApiPromptOverrideEnabled() {
        return Boolean.TRUE.equals(apiPromptOverride);
    }
    public static final double DEFAULT_FAQ_DIRECT_THRESHOLD = 0.92;
    public static final double MIN_FAQ_DIRECT_THRESHOLD = 0.80;
    public static final double MAX_FAQ_DIRECT_THRESHOLD = 0.99;
    public Boolean getFaqDirectAnswer() {
        return faqDirectAnswer;
    }
    public void setFaqDirectAnswer(Boolean faqDirectAnswer) {
        this.faqDirectAnswer = faqDirectAnswer;
    }
    public boolean isFaqDirectAnswerEnabled() {
        return Boolean.TRUE.equals(faqDirectAnswer);
    }
    public Double getFaqDirectThreshold() {
        return faqDirectThreshold;
    }
    public void setFaqDirectThreshold(Double faqDirectThreshold) {
        this.faqDirectThreshold = faqDirectThreshold;
    }
    /** 生效的门槛：没设置用 0.92，超出范围时收到 0.80~0.99 */
    public double resolveFaqDirectThreshold() {
        return clampFaqDirectThreshold(faqDirectThreshold);
    }
    public static double clampFaqDirectThreshold(Double value) {
        if (value == null || value.isNaN()) {
            return DEFAULT_FAQ_DIRECT_THRESHOLD;
        }
        return Math.max(MIN_FAQ_DIRECT_THRESHOLD, Math.min(MAX_FAQ_DIRECT_THRESHOLD, value));
    }
    public static final String FAQ_MISS_FALLBACK = "FALLBACK";
    public static final String FAQ_MISS_FIXED = "FIXED";
    public static final int MAX_FAQ_MISS_REPLY_CHARS = 500;
    public static final String DEFAULT_FAQ_MISS_REPLY = "抱歉，这个问题我暂时无法回答，您可以咨询现场服务台工作人员。";
    public static String normalizeFaqMissMode(String mode) {
        return mode != null && FAQ_MISS_FIXED.equalsIgnoreCase(mode.strip()) ? FAQ_MISS_FIXED : FAQ_MISS_FALLBACK;
    }
    public String getFaqDirectMissMode() {
        return faqDirectMissMode;
    }
    public void setFaqDirectMissMode(String faqDirectMissMode) {
        this.faqDirectMissMode = faqDirectMissMode;
    }
    public boolean isFaqMissFixedReply() {
        return FAQ_MISS_FIXED.equals(normalizeFaqMissMode(faqDirectMissMode));
    }
    public String getFaqDirectMissReply() {
        return faqDirectMissReply;
    }
    public void setFaqDirectMissReply(String faqDirectMissReply) {
        this.faqDirectMissReply = faqDirectMissReply;
    }
    /** 生效的固定回答：没填用默认话术 */
    public String resolveFaqMissReply() {
        return faqDirectMissReply == null || faqDirectMissReply.isBlank() ? DEFAULT_FAQ_MISS_REPLY : faqDirectMissReply.strip();
    }
    public Boolean getFaqDirectSkipOnPrompt() {
        return faqDirectSkipOnPrompt;
    }
    public void setFaqDirectSkipOnPrompt(Boolean faqDirectSkipOnPrompt) {
        this.faqDirectSkipOnPrompt = faqDirectSkipOnPrompt;
    }

    public void setMaxTokens(Integer maxTokens) {
        this.maxTokens = maxTokens;
    }

    public List<String> getTags() {
        return tags;
    }

    public void setTags(List<String> tags) {
        this.tags = tags;
    }

    public AgentStatus getStatus() {
        return status;
    }

    public void setStatus(AgentStatus status) {
        this.status = status;
    }

    public Long getCallCount() {
        return callCount;
    }

    public void setCallCount(Long callCount) {
        this.callCount = callCount;
    }

    public Double getAvgResponseTimeMs() {
        return avgResponseTimeMs;
    }

    public void setAvgResponseTimeMs(Double avgResponseTimeMs) {
        this.avgResponseTimeMs = avgResponseTimeMs;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getToolsConfig() {
        return toolsConfig;
    }

    public void setToolsConfig(String toolsConfig) {
        this.toolsConfig = toolsConfig;
    }

    public List<String> getKnowledgeBaseIds() {
        return knowledgeBaseIds;
    }

    public void setKnowledgeBaseIds(List<String> knowledgeBaseIds) {
        this.knowledgeBaseIds = knowledgeBaseIds != null ? knowledgeBaseIds : new ArrayList<>();
    }

    public static final String KNOWLEDGE_PRE_RETRIEVE = "PRE_RETRIEVE";
    public static final String KNOWLEDGE_AGENTIC = "AGENTIC";
    /** 深度检索（专业版） */
    public static final String KNOWLEDGE_VERIFIED = "VERIFIED";

    public String getPrimaryProviderId() {
        return primaryProviderId;
    }

    public void setPrimaryProviderId(String primaryProviderId) {
        this.primaryProviderId = primaryProviderId;
    }

    public String getFallbackProviderId() {
        return fallbackProviderId;
    }

    public void setFallbackProviderId(String fallbackProviderId) {
        this.fallbackProviderId = fallbackProviderId;
    }

    public com.shimeta.rag.deep.VerifiedPolicy getVerifiedPolicy() {
        return verifiedPolicy;
    }

    public void setVerifiedPolicy(com.shimeta.rag.deep.VerifiedPolicy verifiedPolicy) {
        this.verifiedPolicy = verifiedPolicy;
    }

    public Long getVerifiedPolicyRevision() {
        return verifiedPolicyRevision;
    }

    public void setVerifiedPolicyRevision(Long verifiedPolicyRevision) {
        this.verifiedPolicyRevision = verifiedPolicyRevision;
    }

    public String getKnowledgeMode() {
        return knowledgeMode;
    }

    public void setKnowledgeMode(String knowledgeMode) {
        this.knowledgeMode = knowledgeMode;
    }

    /** 规范化知识库使用方式：大小写不敏感，空值取先检索后回答，其他取值拒绝 */
    public static String normalizeKnowledgeMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return KNOWLEDGE_PRE_RETRIEVE;
        }
        String upper = mode.trim().toUpperCase(java.util.Locale.ROOT);
        if (!KNOWLEDGE_PRE_RETRIEVE.equals(upper) && !KNOWLEDGE_AGENTIC.equals(upper) && !KNOWLEDGE_VERIFIED.equals(upper)) {
            throw new IllegalArgumentException("知识库使用方式只能是 PRE_RETRIEVE（先检索后回答）或 AGENTIC（模型自主检索）或 VERIFIED（深度检索）");
        }
        return upper;
    }

    /** 是否由模型自己决定什么时候检索知识库 */
    @JsonIgnore
    public boolean isAgenticKnowledge() {
        return KNOWLEDGE_AGENTIC.equalsIgnoreCase(knowledgeMode == null ? "" : knowledgeMode.trim());
    }

    public List<String> getSkillIds() {
        return skillIds;
    }

    public void setSkillIds(List<String> skillIds) {
        this.skillIds = skillIds;
    }

    @JsonIgnore
    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    @PrePersist
    void onCreate() {
        if (id == null || id.isBlank()) {
            id = "agent-" + UUID.randomUUID().toString().substring(0, 8);
        }
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
        if (status == null) {
            status = AgentStatus.RUNNING;
        }
        if (memoryCompression == null) {
            memoryCompression = false;
        }
        if (apiPromptOverride == null) {
            apiPromptOverride = false;
        }
        if (visionAnswer == null) {
            visionAnswer = false;
        }
        if (faqDirectAnswer == null) {
            faqDirectAnswer = false;
        }
        if (faqDirectSkipOnPrompt == null) {
            faqDirectSkipOnPrompt = false;
        }
        if (faqDirectMissMode == null) {
            faqDirectMissMode = FAQ_MISS_FALLBACK;
        }
        if (callCount == null) {
            callCount = 0L;
        }
        if (avgResponseTimeMs == null) {
            avgResponseTimeMs = 0.0;
        }
        if (avatar == null || avatar.isBlank()) {
            avatar = "🤖";
        }
        if (tags == null) {
            tags = new ArrayList<>();
        }
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public String getOwnerUsername() {
        return ownerUsername;
    }

    public void setOwnerUsername(String ownerUsername) {
        this.ownerUsername = ownerUsername;
    }

    public Boolean getIsSystem() {
        return isSystem;
    }

    public void setIsSystem(Boolean isSystem) {
        this.isSystem = isSystem;
    }

    public List<PromptVariable> getPromptVariables() {
        return promptVariables;
    }

    public void setPromptVariables(List<PromptVariable> promptVariables) {
        this.promptVariables = promptVariables;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
