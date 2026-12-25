package com.shimeta.service;

import com.shimeta.model.AgentConversation;
import com.shimeta.model.AgentConversationMessage;
import com.shimeta.model.ChatMessage;
import com.shimeta.model.ConversationDetail;
import com.shimeta.model.PageResult;
import com.shimeta.repository.AgentConversationMessageRepository;
import com.shimeta.repository.AgentConversationRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
@Transactional
public class AgentConversationService {

    private final AgentConversationRepository conversationRepository;
    private final AgentConversationMessageRepository messageRepository;

    public AgentConversationService(AgentConversationRepository conversationRepository,
                                    AgentConversationMessageRepository messageRepository) {
        this.conversationRepository = conversationRepository;
        this.messageRepository = messageRepository;
    }

    /**
     * 开放接口的上下文记忆：取会话最近 turns 轮问答，按时间正序返回。
     * 会话必须属于该智能体、且属于同一调用方（account），否则返回空，避免拿别人的会话 ID 读到对话内容。
     */
    /** 会话是否已存在且属于该智能体（与写入对话时沿用已有会话的判断一致） */
    @Transactional(readOnly = true)
    public boolean belongsToAgent(String agentId, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return false;
        }
        return conversationRepository.findById(conversationId.trim())
                .map(c -> agentId.equals(c.getAgentId()))
                .orElse(false);
    }

    @Transactional(readOnly = true)
    public boolean belongsToCaller(String agentId, String conversationId, String account) {
        return conversationRepository.findById(conversationId.trim())
                .filter(c -> agentId.equals(c.getAgentId()) && account.equals(c.getAccount())).isPresent();
    }

    /** 预先分配一个新会话 ID（格式与自动生成的一致），在真正写入对话时才创建会话 */
    public static String newConversationId() {
        return "conv-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    @Transactional(readOnly = true)
    public Optional<String> getMemorySummary(String agentId, String conversationId, String account) {
        if (conversationId == null || conversationId.isBlank()) {
            return Optional.empty();
        }
        return conversationRepository.findById(conversationId.trim())
                .filter(c -> agentId != null && agentId.equals(c.getAgentId()))
                .filter(c -> account == null || account.isBlank() || account.trim().equals(c.getAccount()))
                .map(AgentConversation::getMemorySummary)
                .filter(s -> s != null && !s.isBlank());
    }

    @Transactional(readOnly = true)
    public List<ChatMessage> recentHistory(String agentId, String conversationId, String account, int turns) {
        if (turns <= 0 || conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        Optional<AgentConversation> conversation = conversationRepository.findById(conversationId.trim())
                .filter(c -> agentId.equals(c.getAgentId()))
                .filter(c -> account != null && account.trim().equals(c.getAccount()));
        if (conversation.isEmpty()) {
            return List.of();
        }
        List<AgentConversationMessage> latest = messageRepository.findByConversationIdOrderByCreatedAtDesc(
                conversation.get().getId(), PageRequest.of(0, turns * 2));
        List<ChatMessage> history = new ArrayList<>();
        for (int i = latest.size() - 1; i >= 0; i--) {
            AgentConversationMessage m = latest.get(i);
            history.add(new ChatMessage(m.getRole(), m.getContent()));
        }
        return history;
    }

    public AgentConversation appendTurn(String agentId, String conversationId, String account,
                                        String userMessage, String assistantReply, String model,
                                        long latencyMs, int tokensUsed) {
        return appendTurn(agentId, conversationId, account, userMessage, assistantReply, model, latencyMs, tokensUsed, null);
    }

    /** @param newConversationId 需要新建会话时使用的 ID（服务端预先分配）；为空则自动生成 */
    public AgentConversation appendTurn(String agentId, String conversationId, String account,
                                        String userMessage, String assistantReply, String model,
                                        long latencyMs, int tokensUsed, String newConversationId) {
        com.shimeta.trace.ChatTraceContext traceCtx = com.shimeta.trace.ChatTraceContext.current();
        String traceJson = traceCtx != null ? traceCtx.getSerializedTrace() : null;
        return appendTurn(agentId, conversationId, account, userMessage, assistantReply, model,
                latencyMs, tokensUsed, newConversationId, traceJson);
    }

    public AgentConversation appendTurn(String agentId, String conversationId, String account,
                                        String userMessage, String assistantReply, String model,
                                        long latencyMs, int tokensUsed, String newConversationId, String traceJson) {
        AgentConversation conversation = resolveConversation(agentId, conversationId, account, userMessage, newConversationId);
        LocalDateTime now = LocalDateTime.now();

        AgentConversationMessage user = new AgentConversationMessage();
        user.setConversationId(conversation.getId());
        user.setRole("user");
        user.setContent(userMessage);
        user.setCreatedAt(now);
        messageRepository.save(user);

        AgentConversationMessage assistant = new AgentConversationMessage();
        assistant.setConversationId(conversation.getId());
        assistant.setRole("assistant");
        assistant.setContent(assistantReply);
        assistant.setModel(model);
        assistant.setLatencyMs(latencyMs);
        assistant.setTokensUsed(tokensUsed);
        assistant.setTraceJson(traceJson);
        assistant.setCreatedAt(now.plusNanos(1_000_000));
        messageRepository.save(assistant);

        conversation.setMessageCount(conversation.getMessageCount() + 2);
        conversation.setLastModel(model);
        conversation.setTotalTokens(conversation.getTotalTokens() + Math.max(0, tokensUsed));
        conversation.setUpdatedAt(now);
        if (account != null && !account.isBlank()) {
            conversation.setAccount(account.trim());
        }
        return conversationRepository.save(conversation);
    }

    /**
     * 给会话里最近一条回答记下图片、视频和导航地图，重新打开会话时可以还原。没有任何附件时不写。
     * 只写服务端生成的内容（FAQ 附件地址、经过校验的导航卡片），不接受客户端传入。
     */
    @Transactional
    public void saveReplyAttachments(String conversationId, java.util.List<String> images, java.util.List<String> videos,
                                     com.shimeta.mcp.NavigationTurn.MapCard navigation) {
        saveReplyAttachments(conversationId, images, videos, navigation, null);
    }

    /** figures：图文知识库配图，只存图片 ID（地址有有效期，重新打开会话时重新签名） */
    @Transactional
    public void saveReplyAttachments(String conversationId, java.util.List<String> images, java.util.List<String> videos,
                                     com.shimeta.mcp.NavigationTurn.MapCard navigation,
                                     java.util.List<com.shimeta.model.ChatAttachment> figures) {
        boolean hasImages = images != null && !images.isEmpty();
        boolean hasVideos = videos != null && !videos.isEmpty();
        boolean hasFigures = figures != null && !figures.isEmpty();
        if (conversationId == null || (!hasImages && !hasVideos && navigation == null && !hasFigures)) {
            return;
        }
        var latest = messageRepository.findByConversationIdOrderByCreatedAtDesc(conversationId,
                org.springframework.data.domain.PageRequest.of(0, 1));
        if (latest.isEmpty() || !"assistant".equals(latest.get(0).getRole())) {
            return;
        }
        java.util.Map<String, Object> data = new java.util.LinkedHashMap<>();
        if (hasImages) {
            data.put("images", images);
        }
        if (hasVideos) {
            data.put("videos", videos);
        }
        if (navigation != null) {
            data.put("navigation", navigation);
        }
        if (hasFigures) {
            data.put("figureIds", figures.stream().map(com.shimeta.model.ChatAttachment::figureId).toList());
        }
        try {
            AgentConversationMessage m = latest.get(0);
            m.setAttachmentsJson(ATTACHMENT_MAPPER.writeValueAsString(data));
            messageRepository.save(m);
        } catch (Exception e) {
            log.warn("保存回答附件失败: {}", e.getMessage());
        }
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AgentConversationService.class);
    private static final com.fasterxml.jackson.databind.ObjectMapper ATTACHMENT_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    @Transactional(readOnly = true)
    public PageResult<AgentConversation> listLogs(String agentId, String range, String keyword,
                                                  String sort, String order, int page, int size) {
        return listLogs(null, null, agentId, range, keyword, sort, order, page, size);
    }

    @Transactional(readOnly = true)
    public PageResult<AgentConversation> listLogs(com.shimeta.model.Agent agent,
                                                  com.shimeta.security.CurrentActor actor,
                                                  String range, String keyword,
                                                  String sort, String order, int page, int size) {
        String agentId = agent != null ? agent.getId() : null;
        return listLogs(agent, actor, agentId, range, keyword, sort, order, page, size);
    }

    private PageResult<AgentConversation> listLogs(com.shimeta.model.Agent agent,
                                                   com.shimeta.security.CurrentActor actor,
                                                   String agentId, String range, String keyword,
                                                   String sort, String order, int page, int size) {
        LocalDate[] bounds = TimeRange.resolve(range);
        String kw = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        boolean asc = "asc".equalsIgnoreCase(order);
        Comparator<AgentConversation> comparator = "updatedAt".equalsIgnoreCase(sort)
                ? Comparator.comparing(AgentConversation::getUpdatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                : Comparator.comparing(AgentConversation::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()));
        if (!asc) {
            comparator = comparator.reversed();
        }

        boolean isOwnerOrAdmin = actor == null || actor.isSuperAdmin()
                || (agent != null && actor.getUserId() != null && actor.getUserId().equals(agent.getOwnerId()));

        List<AgentConversation> filtered = conversationRepository.findByAgentIdOrderByUpdatedAtDesc(agentId).stream()
                .filter(item -> inRange(item.getCreatedAt(), bounds))
                .filter(item -> {
                    if (isOwnerOrAdmin) {
                        return true;
                    }
                    return actor.getUsername() != null && actor.getUsername().equalsIgnoreCase(item.getAccount());
                })
                .filter(item -> kw.isEmpty()
                        || contains(item.getTitle(), kw)
                        || contains(item.getAccount(), kw))
                .sorted(comparator)
                .collect(Collectors.toList());

        int total = filtered.size();
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, size);
        int from = Math.min((safePage - 1) * safeSize, total);
        int to = Math.min(from + safeSize, total);
        return new PageResult<>(filtered.subList(from, to), total, safePage, safeSize);
    }

    @Transactional(readOnly = true)
    public Optional<ConversationDetail> getDetail(String agentId, String conversationId) {
        return conversationRepository.findById(conversationId)
                .filter(item -> agentId.equals(item.getAgentId()))
                .map(item -> new ConversationDetail(
                        item,
                        messageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId)
                ));
    }

    @Transactional(readOnly = true)
    public Optional<ConversationDetail> getDetail(com.shimeta.model.Agent agent,
                                                  com.shimeta.security.CurrentActor actor,
                                                  String conversationId) {
        if (agent == null) {
            return Optional.empty();
        }
        Optional<AgentConversation> opt = conversationRepository.findById(conversationId)
                .filter(item -> agent.getId().equals(item.getAgentId()));
        if (opt.isEmpty()) {
            return Optional.empty();
        }

        boolean isOwnerOrAdmin = actor == null || actor.isSuperAdmin()
                || (actor.getUserId() != null && actor.getUserId().equals(agent.getOwnerId()));
        if (!isOwnerOrAdmin) {
            String account = opt.get().getAccount();
            if (account == null || !account.equalsIgnoreCase(actor.getUsername())) {
                throw new IllegalStateException("权限不足：无法查看其他用户的会话记录");
            }
        }

        return Optional.of(new ConversationDetail(
                opt.get(),
                messageRepository.findByConversationIdOrderByCreatedAtAsc(conversationId)
        ));
    }

    @Transactional(readOnly = true)
    public Map<String, String> latestModelByAgent() {
        return latestModelByAgent(null);
    }

    @Transactional(readOnly = true)
    public Map<String, String> latestModelByAgent(java.util.Set<String> allowedAgentIds) {
        Map<String, String> latest = new LinkedHashMap<>();
        conversationRepository.findAll().stream()
                .filter(item -> allowedAgentIds == null || allowedAgentIds.contains(item.getAgentId()))
                .sorted(Comparator.comparing(AgentConversation::getUpdatedAt, Comparator.nullsLast(Comparator.naturalOrder())).reversed())
                .forEach(item -> {
                    if (item.getAgentId() == null || item.getAgentId().isBlank()) {
                        return;
                    }
                    if (item.getLastModel() == null || item.getLastModel().isBlank()) {
                        return;
                    }
                    latest.putIfAbsent(item.getAgentId(), item.getLastModel().trim());
                });
        return latest;
    }

    @Transactional(readOnly = true)
    public Map<String, Long> tokenUsageByModel(LocalDate start, LocalDate end) {
        return tokenUsageByModel(null, null, start, end);
    }

    @Transactional(readOnly = true)
    public Map<String, Long> tokenUsageByModel(String agentId, LocalDate start, LocalDate end) {
        return tokenUsageByModel(agentId, null, start, end);
    }

    @Transactional(readOnly = true)
    public Map<String, Long> tokenUsageByModel(String agentId, java.util.Set<String> allowedAgentIds, LocalDate start, LocalDate end) {
        LocalDateTime from = (start == null ? LocalDate.of(2020, 1, 1) : start).atStartOfDay();
        LocalDateTime to = (end == null ? LocalDate.now() : end).plusDays(1).atStartOfDay();
        final java.util.Set<String> targetAgentIds = (agentId != null && !agentId.isBlank())
                ? java.util.Set.of(agentId)
                : allowedAgentIds;
        Map<String, Long> usage = new LinkedHashMap<>();
        if (targetAgentIds != null && targetAgentIds.isEmpty()) {
            return usage;
        }
        List<Object[]> rows = targetAgentIds == null
                ? messageRepository.sumTokensByModel(from, to)
                : messageRepository.sumTokensByModelForAgents(targetAgentIds, from, to);
        for (Object[] row : rows) {
            String model = row[0] == null || row[0].toString().isBlank() ? "未指定" : row[0].toString().trim();
            usage.merge(model, ((Number) row[1]).longValue(), Long::sum);
        }
        return usage;
    }

    @Transactional(readOnly = true)
    public Map<String, Long> callCountByModel(String agentId, java.util.Set<String> allowedAgentIds, LocalDate start, LocalDate end) {
        LocalDateTime from = (start == null ? LocalDate.of(2020, 1, 1) : start).atStartOfDay();
        LocalDateTime to = (end == null ? LocalDate.now() : end).plusDays(1).atStartOfDay();
        final java.util.Set<String> targetAgentIds = (agentId != null && !agentId.isBlank())
                ? java.util.Set.of(agentId)
                : allowedAgentIds;
        Map<String, Long> counts = new LinkedHashMap<>();
        if (targetAgentIds != null && targetAgentIds.isEmpty()) {
            return counts;
        }
        List<Object[]> rows = targetAgentIds == null
                ? messageRepository.countCallsByModel(from, to)
                : messageRepository.countCallsByModelForAgents(targetAgentIds, from, to);
        if (rows == null) {
            return counts;
        }
        for (Object[] row : rows) {
            String model = row[0] == null || row[0].toString().isBlank() ? "未指定" : row[0].toString().trim();
            counts.merge(model, ((Number) row[1]).longValue(), Long::sum);
        }
        return counts;
    }

    @Transactional(readOnly = true)
    public List<AgentConversation> listInRange(String agentId, String range) {
        LocalDate[] bounds = TimeRange.resolve(range);
        return conversationRepository.findByAgentIdOrderByUpdatedAtDesc(agentId).stream()
                .filter(item -> inRange(item.getCreatedAt(), bounds))
                .collect(Collectors.toList());
    }

    private AgentConversation resolveConversation(String agentId, String conversationId, String account, String userMessage,
                                                  String newConversationId) {
        if (conversationId != null && !conversationId.isBlank()) {
            Optional<AgentConversation> existing = conversationRepository.findById(conversationId.trim());
            if (existing.isPresent() && agentId.equals(existing.get().getAgentId())
                    && (existing.get().getAccount() == null || !existing.get().getAccount().startsWith("nav:")
                        || existing.get().getAccount().equals(account))) {
                return existing.get();
            }
        }
        AgentConversation created = new AgentConversation();
        if (newConversationId != null && !newConversationId.isBlank() && !conversationRepository.existsById(newConversationId)) {
            created.setId(newConversationId);
        }
        created.setAgentId(agentId);
        created.setTitle(truncateTitle(userMessage));
        created.setAccount(account != null && !account.isBlank() ? account.trim() : "debug");
        created.setMessageCount(0);
        return conversationRepository.save(created);
    }

    private static boolean inRange(LocalDateTime time, LocalDate[] bounds) {
        if (time == null) {
            return false;
        }
        LocalDate day = time.toLocalDate();
        if (bounds[0] != null && day.isBefore(bounds[0])) {
            return false;
        }
        return bounds[1] == null || !day.isAfter(bounds[1]);
    }

    private static boolean contains(String value, String kw) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(kw);
    }

    private static String truncateTitle(String raw) {
        if (raw == null || raw.isBlank()) {
            return "未命名会话";
        }
        String title = raw.trim().replaceAll("\\s+", " ");
        return title.length() <= 80 ? title : title.substring(0, 80);
    }
}
