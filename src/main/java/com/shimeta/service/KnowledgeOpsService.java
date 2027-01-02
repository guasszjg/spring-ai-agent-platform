package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversationMessage;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.ChatResponse;
import com.shimeta.model.FaqDecision;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeCorrection;
import com.shimeta.repository.AgentConversationMessageRepository;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeCorrectionRepository;
import com.shimeta.security.CurrentActor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 知识运营看板（v2.2 E）。
 * <p>每轮对话结束时写一条决策事件（{@link #record}）：FAQ 直答是否尝试、结果、候选分数、实际回复途径、首字耗时。
 * 不保存问题原文，列表里的问题按 user_message_id 回查会话消息。评测不写；写失败只计数，不影响回答。</p>
 * <p>口径：直答率 = 命中 ÷ 尝试；业务未命中率 = 未命中 ÷（尝试 − 技术异常）；模型兜底率 = 没命中后交给模型 ÷ 尝试。
 * 按知识库看时，命中算在返回的 FAQ 所在库，未命中算在本轮用到的每个库；在别的库命中的轮次不计入这个库。
 * 默认只统计线上渠道（开放接口、分享链接、第三方机器人），调试另选。</p>
 */
@Service
public class KnowledgeOpsService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeOpsService.class);
    static final List<String> PROD_CHANNELS = List.of("api", "share", "im");
    static final double NEAR_GAP = 0.05;

    private final JdbcTemplate jdbc;
    private final AgentConversationMessageRepository messageRepository;
    private final AgentService agentService;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final KnowledgeCorrectionRepository correctionRepository;
    private final ResourceAuthorizationService authorizationService;
    private final AtomicLong writeFailures = new AtomicLong();

    @Value("${app.ops.event-retention-days:30}")
    int retentionDays = 30;

    public KnowledgeOpsService(JdbcTemplate jdbc, AgentConversationMessageRepository messageRepository,
                               AgentService agentService, KnowledgeBaseRepository knowledgeBaseRepository,
                               KnowledgeCorrectionRepository correctionRepository,
                               ResourceAuthorizationService authorizationService) {
        this.jdbc = jdbc;
        this.messageRepository = messageRepository;
        this.agentService = agentService;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.correctionRepository = correctionRepository;
        this.authorizationService = authorizationService;
    }

    // ==================== 写事件 ====================

    public void record(ChatRequest req, ChatResponse resp, RuntimeException error, long startTime, long firstDeltaAt) {
        try {
            String agentId = resp != null && resp.getAgentId() != null ? resp.getAgentId() : req.getAgentId();
            if (agentId == null) {
                return;
            }
            FaqDecision d = req.getFaqDecision() != null ? req.getFaqDecision() : new FaqDecision();
            long now = System.currentTimeMillis();
            String path = replyPath(resp, error);
            boolean success = error == null && resp != null && !Boolean.TRUE.equals(resp.getDegraded());
            long elapsed = Math.max(0, now - startTime);
            Long firstToken = firstDeltaAt > 0 ? Math.max(0, firstDeltaAt - startTime)
                    : resp != null && resp.getTrace() != null && resp.getTrace().getFirstTokenMs() != null
                    ? resp.getTrace().getFirstTokenMs() : success ? elapsed : null;
            String conversationId = resp == null ? null : resp.getConversationId();
            String messageId = null;
            String userMessageId = null;
            if (conversationId != null) {
                List<AgentConversationMessage> last = messageRepository.findByConversationIdOrderByCreatedAtDesc(
                        conversationId, PageRequest.of(0, 2));
                for (AgentConversationMessage m : last) {
                    if ("assistant".equals(m.getRole()) && messageId == null) {
                        messageId = m.getId();
                    } else if ("user".equals(m.getRole()) && userMessageId == null) {
                        userMessageId = m.getId();
                    }
                }
            }
            String kbIds = kbKey(req.getEffectiveKnowledgeBaseIds());
            jdbc.update("""
                    INSERT INTO knowledge_ops_events (id, agent_id, channel, conversation_id, message_id, user_message_id,
                        kb_ids, faq_outcome, faq_id, hit_kb_id, method, reason, top_score, top_question, threshold,
                        reply_path, success, first_token_ms, elapsed_ms, prompt_tokens, completion_tokens, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    "oe-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20), agentId,
                    channel(req.getChannel()), conversationId, messageId, userMessageId, kbIds, d.getOutcome(),
                    d.getFaqId(), d.getKnowledgeBaseId(), d.getMethod(), limit(d.getReason(), 300), d.getTopScore(),
                    limit(d.getTopQuestion(), 500), d.getThreshold(), path, success, firstToken, elapsed,
                    resp == null || resp.getPromptTokens() == null ? 0 : resp.getPromptTokens(),
                    resp == null || resp.getCompletionTokens() == null ? 0 : resp.getCompletionTokens(),
                    Timestamp.valueOf(LocalDateTime.now()));
        } catch (RuntimeException e) {
            writeFailures.incrementAndGet();
            log.warn("写运营事件失败: {}", e.getMessage());
        }
    }

    static String replyPath(ChatResponse resp, RuntimeException error) {
        if (error != null || resp == null) {
            return "ERROR";
        }
        if ("FAQ".equals(resp.getSource())) {
            return "FAQ";
        }
        if ("FAQ_MISS".equals(resp.getSource())) {
            return "FIXED";
        }
        return "MODEL";
    }

    static String channel(String c) {
        if (c == null || c.isBlank()) {
            return "debug";
        }
        String v = c.trim().toLowerCase(Locale.ROOT);
        return v.length() > 16 ? v.substring(0, 16) : v;
    }

    /** 知识库列表存成 ,kb1,kb2, 方便按库 LIKE 查询 */
    static String kbKey(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder(",");
        for (String id : ids) {
            if (id != null && !id.isBlank()) {
                sb.append(id.trim()).append(',');
            }
        }
        String s = sb.toString();
        return s.length() <= 1 ? null : limit(s, 1000);
    }

    /** 每天凌晨清理超过保留天数的明细 */
    @Scheduled(cron = "0 40 3 * * ?")
    public void cleanup() {
        try {
            int n = jdbc.update("DELETE FROM knowledge_ops_events WHERE created_at < ?",
                    Timestamp.valueOf(LocalDateTime.now().minusDays(Math.max(1, retentionDays))));
            if (n > 0) {
                log.info("清理运营事件 {} 条（保留 {} 天）", n, retentionDays);
            }
        } catch (RuntimeException e) {
            log.warn("清理运营事件失败: {}", e.getMessage());
        }
    }

    // ==================== 查询 ====================

    public record Query(String agentId, String knowledgeBaseId, String filterAgentId, Integer days, String channel) {
    }

    /** 查询范围：时间、渠道、智能体或知识库；按知识库看时只统计自己能看的智能体 */
    record Scope(String agentId, String kbId, List<String> agentIds, LocalDateTime from, LocalDateTime to,
                 List<String> channels, List<String> allAgentIds) {
        Scope(String agentId, String kbId, List<String> agentIds, LocalDateTime from, LocalDateTime to, List<String> channels) {
            this(agentId, kbId, agentIds, from, to, channels, agentIds);
        }
    }

    public Map<String, Object> dashboard(Query q, CurrentActor actor) {
        Scope scope = scope(q, actor);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("from", scope.from().toLocalDate().toString());
        v.put("to", scope.to().toLocalDate().minusDays(1).toString());
        v.put("channels", scope.channels());
        v.put("retentionDays", retentionDays);
        v.put("summary", summary(scope));
        v.put("trend", trend(scope));
        v.put("deep", deepStats(scope));
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String type : LISTS.keySet()) {
            counts.put(type, countList(scope, LISTS.get(type)[0]));
        }
        v.put("listCounts", counts);
        v.put("pendingCorrections", scope.kbId() != null
                ? correctionRepository.countByKnowledgeBaseIdAndStatus(scope.kbId(), KnowledgeCorrection.PENDING)
                : correctionRepository.countByAgentIdAndStatus(scope.agentId(), KnowledgeCorrection.PENDING));
        v.put("writeFailures", writeFailures.get());
        // 没选调试时，告诉前端同一范围里调试页有多少轮，方便一键切过去看
        if (!scope.channels().contains("debug")) {
            List<Object> args = new ArrayList<>();
            String where = baseWhere(new Scope(scope.agentId(), scope.kbId(), scope.agentIds(), scope.from(), scope.to(),
                    List.of("debug")), args);
            Long n = jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_ops_events e WHERE " + where, Long.class, args.toArray());
            v.put("debugTotal", n == null ? 0 : n);
        }
        if (scope.kbId() != null) {
            v.put("agents", agentsOf(scope));
        }
        return v;
    }

    Scope scope(Query q, CurrentActor actor) {
        int days = q.days() == null ? 7 : Math.max(1, Math.min(retentionDays, q.days()));
        LocalDateTime to = LocalDate.now().plusDays(1).atStartOfDay();
        LocalDateTime from = to.minusDays(days);
        String ch = q.channel() == null || q.channel().isBlank() ? "prod" : q.channel().trim().toLowerCase(Locale.ROOT);
        List<String> channels = switch (ch) {
            case "prod" -> PROD_CHANNELS;
            case "all" -> List.of("api", "share", "im", "debug");
            case "api", "share", "im", "debug" -> List.of(ch);
            default -> throw new IllegalArgumentException("渠道不对：" + q.channel());
        };
        if (q.agentId() != null && !q.agentId().isBlank()) {
            Agent agent = agentService.getById(q.agentId()).orElseThrow(() -> new IllegalArgumentException("智能体不存在"));
            if (actor == null || !authorizationService.canViewAgent(actor, agent)) {
                throw new IllegalStateException("权限不足：无法查看该智能体");
            }
            return new Scope(agent.getId(), null, null, from, to, channels);
        }
        String kbId = q.knowledgeBaseId();
        KnowledgeBase kb = kbId == null ? null : knowledgeBaseRepository.findById(kbId).orElse(null);
        if (kb == null) {
            throw new IllegalArgumentException("知识库不存在");
        }
        if (actor == null || !authorizationService.canViewKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权查看该知识库");
        }
        // 只看自己能看的智能体的对话
        List<Object> args = new ArrayList<>();
        String where = baseWhere(new Scope(null, kbId, null, from, to, channels), args);
        List<String> ids = jdbc.queryForList("SELECT DISTINCT e.agent_id FROM knowledge_ops_events e WHERE " + where,
                String.class, args.toArray());
        List<String> visible = new ArrayList<>();
        for (String id : ids) {
            agentService.getById(id).filter(a -> authorizationService.canViewAgent(actor, a)).ifPresent(a -> visible.add(a.getId()));
        }
        List<String> filtered = new ArrayList<>(visible);
        if (q.filterAgentId() != null && !q.filterAgentId().isBlank()) {
            filtered.retainAll(List.of(q.filterAgentId().trim()));
        }
        return new Scope(null, kbId, filtered, from, to, channels, visible);
    }

    static String baseWhere(Scope s, List<Object> args) {
        StringBuilder w = new StringBuilder("e.created_at >= ? AND e.created_at < ?");
        args.add(Timestamp.valueOf(s.from()));
        args.add(Timestamp.valueOf(s.to()));
        w.append(" AND e.channel IN (").append("?,".repeat(s.channels().size()));
        w.setLength(w.length() - 1);
        w.append(')');
        args.addAll(s.channels());
        if (s.agentId() != null) {
            w.append(" AND e.agent_id = ?");
            args.add(s.agentId());
        }
        if (s.kbId() != null) {
            // 命中算在 FAQ 所在库；未命中、跳过算在本轮用到的每个库
            w.append(" AND (e.hit_kb_id = ? OR (e.kb_ids LIKE ? AND e.faq_outcome <> 'HIT'))");
            args.add(s.kbId());
            args.add("%," + s.kbId() + ",%");
        }
        if (s.agentIds() != null) {
            if (s.agentIds().isEmpty()) {
                w.append(" AND 1 = 0");
            } else {
                w.append(" AND e.agent_id IN (").append("?,".repeat(s.agentIds().size()));
                w.setLength(w.length() - 1);
                w.append(')');
                args.addAll(s.agentIds());
            }
        }
        return w.toString();
    }

    private Map<String, Object> summary(Scope s) {
        List<Object> args = new ArrayList<>();
        String where = baseWhere(s, args);
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT COUNT(*) AS total,
                  COUNT(*) FILTER (WHERE e.faq_outcome IN ('HIT','MISS','TECHNICAL')) AS attempted,
                  COUNT(*) FILTER (WHERE e.faq_outcome = 'HIT') AS hits,
                  COUNT(*) FILTER (WHERE e.faq_outcome = 'MISS') AS misses,
                  COUNT(*) FILTER (WHERE e.faq_outcome = 'TECHNICAL') AS technical,
                  COUNT(*) FILTER (WHERE e.faq_outcome IN ('OFF','SKIPPED')) AS skipped,
                  COUNT(*) FILTER (WHERE e.faq_outcome IN ('MISS','TECHNICAL') AND e.reply_path = 'MODEL') AS fallback,
                  COUNT(*) FILTER (WHERE e.reply_path = 'FIXED') AS fixed,
                  COUNT(*) FILTER (WHERE NOT e.success) AS failed,
                  percentile_disc(0.5) WITHIN GROUP (ORDER BY e.first_token_ms) FILTER (WHERE e.success AND e.reply_path IN ('FAQ','FIXED')) AS direct_p50,
                  percentile_disc(0.95) WITHIN GROUP (ORDER BY e.first_token_ms) FILTER (WHERE e.success AND e.reply_path IN ('FAQ','FIXED')) AS direct_p95,
                  percentile_disc(0.5) WITHIN GROUP (ORDER BY e.first_token_ms) FILTER (WHERE e.success AND e.reply_path = 'MODEL') AS model_p50,
                  percentile_disc(0.95) WITHIN GROUP (ORDER BY e.first_token_ms) FILTER (WHERE e.success AND e.reply_path = 'MODEL') AS model_p95,
                  COALESCE(SUM(e.prompt_tokens), 0) AS prompt_tokens,
                  COALESCE(SUM(e.completion_tokens), 0) AS completion_tokens
                FROM knowledge_ops_events e WHERE """ + " " + where, args.toArray());
        return rates(row);
    }

    /** 由计数算比例；分母为 0 时比例为 null（前端显示「暂无数据」） */
    static Map<String, Object> rates(Map<String, Object> row) {
        Map<String, Object> v = new LinkedHashMap<>();
        long total = num(row.get("total"));
        long attempted = num(row.get("attempted"));
        long hits = num(row.get("hits"));
        long misses = num(row.get("misses"));
        long technical = num(row.get("technical"));
        long fallback = num(row.get("fallback"));
        v.put("total", total);
        v.put("attempted", attempted);
        v.put("hits", hits);
        v.put("misses", misses);
        v.put("technical", technical);
        v.put("skipped", num(row.get("skipped")));
        v.put("fallback", fallback);
        v.put("fixed", num(row.get("fixed")));
        v.put("failed", num(row.get("failed")));
        v.put("directRate", rate(hits, attempted));
        v.put("missRate", rate(misses, attempted - technical));
        v.put("fallbackRate", rate(fallback, attempted));
        v.put("directP50", row.get("direct_p50"));
        v.put("directP95", row.get("direct_p95"));
        v.put("modelP50", row.get("model_p50"));
        v.put("modelP95", row.get("model_p95"));
        v.put("promptTokens", num(row.get("prompt_tokens")));
        v.put("completionTokens", num(row.get("completion_tokens")));
        return v;
    }

    private List<Map<String, Object>> trend(Scope s) {
        List<Object> args = new ArrayList<>();
        String where = baseWhere(s, args);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT to_char(date_trunc('day', e.created_at), 'YYYY-MM-DD') AS day, COUNT(*) AS total,
                  COUNT(*) FILTER (WHERE e.faq_outcome IN ('HIT','MISS','TECHNICAL')) AS attempted,
                  COUNT(*) FILTER (WHERE e.faq_outcome = 'HIT') AS hits,
                  COUNT(*) FILTER (WHERE e.faq_outcome = 'MISS') AS misses,
                  COUNT(*) FILTER (WHERE e.faq_outcome = 'TECHNICAL') AS technical,
                  COUNT(*) FILTER (WHERE NOT e.success) AS failed
                FROM knowledge_ops_events e WHERE """ + " " + where + " GROUP BY 1 ORDER BY 1", args.toArray());
        Map<String, Map<String, Object>> byDay = new HashMap<>();
        for (Map<String, Object> r : rows) {
            byDay.put(String.valueOf(r.get("day")), r);
        }
        // 没有数据的日子也列出来，图上不断档
        List<Map<String, Object>> out = new ArrayList<>();
        for (LocalDate d = s.from().toLocalDate(); d.isBefore(s.to().toLocalDate()); d = d.plusDays(1)) {
            Map<String, Object> r = byDay.getOrDefault(d.toString(), Map.of());
            long attempted = num(r.get("attempted"));
            long technical = num(r.get("technical"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("day", d.toString());
            m.put("total", num(r.get("total")));
            m.put("hits", num(r.get("hits")));
            m.put("misses", num(r.get("misses")));
            m.put("failed", num(r.get("failed")));
            m.put("directRate", rate(num(r.get("hits")), attempted));
            m.put("missRate", rate(num(r.get("misses")), attempted - technical));
            out.add(m);
        }
        return out;
    }

    /** 三个问题列表：[额外条件, 排序] */
    static final Map<String, String[]> LISTS = new LinkedHashMap<>();

    static {
        LISTS.put("topMisses", new String[]{"e.faq_outcome = 'MISS'", "n DESC, last DESC"});
        LISTS.put("nearThreshold", new String[]{"e.faq_outcome = 'MISS' AND e.top_score IS NOT NULL AND e.threshold IS NOT NULL"
                + " AND e.top_score >= e.threshold - " + NEAR_GAP, "top DESC, n DESC"});
        LISTS.put("frequent", new String[]{null, "n DESC, last DESC"});
    }

    /** 问题列表分页（按问题原文归并） */
    public com.shimeta.model.PageResult<Map<String, Object>> listPage(Query q, String type, int page, int size, CurrentActor actor) {
        String[] def = LISTS.get(type);
        if (def == null) {
            throw new IllegalArgumentException("列表类型不对：" + type);
        }
        Scope scope = scope(q, actor);
        int p = Math.max(1, page);
        int sz = Math.max(1, Math.min(50, size));
        long total = countList(scope, def[0]);
        List<Map<String, Object>> rows = annotate(list(scope, def[0], def[1], sz, (p - 1) * sz));
        return new com.shimeta.model.PageResult<>(rows, (int) total, p, sz);
    }

    /** 深度检索的数从保存的链路里算，最多看最近 2000 轮 */
    private Map<String, Object> deepStats(Scope s) {
        List<Object> args = new ArrayList<>();
        String where = baseWhere(s, args);
        List<String> traces = jdbc.queryForList("SELECT m.trace_json FROM knowledge_ops_events e"
                + " JOIN agent_conversation_messages m ON m.id = e.message_id WHERE " + where
                + " AND m.trace_json LIKE '%DEEP_RESULT%' ORDER BY e.created_at DESC LIMIT 2000",
                String.class, args.toArray());
        return com.shimeta.rag.deep.DeepTrace.stats(traces);
    }

    private long countList(Scope s, String extra) {
        List<Object> args = new ArrayList<>();
        String where = baseWhere(s, args) + (extra == null ? "" : " AND " + extra);
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM knowledge_ops_events e"
                + " JOIN agent_conversation_messages m ON m.id = e.user_message_id WHERE " + where
                + " GROUP BY m.content) t", Long.class, args.toArray());
        return n == null ? 0 : n;
    }

    /** 按问题原文分组的列表（问题从会话消息回查）；每组带最近一次的会话和消息，前端可以直接打开纠错 */
    private List<Map<String, Object>> list(Scope s, String extra, String order, int limit, int offset) {
        List<Object> args = new ArrayList<>();
        String where = baseWhere(s, args) + (extra == null ? "" : " AND " + extra);
        return jdbc.queryForList("""
                SELECT m.content AS question, COUNT(*) AS n,
                  COUNT(*) FILTER (WHERE e.faq_outcome = 'HIT') AS hits,
                  MAX(e.top_score) AS top,
                  (array_agg(e.top_question ORDER BY e.created_at DESC))[1] AS top_question,
                  (array_agg(e.threshold ORDER BY e.created_at DESC))[1] AS threshold,
                  (array_agg(e.agent_id ORDER BY e.created_at DESC))[1] AS agent_id,
                  (array_agg(e.conversation_id ORDER BY e.created_at DESC))[1] AS conversation_id,
                  (array_agg(e.message_id ORDER BY e.created_at DESC))[1] AS message_id,
                  MAX(e.created_at) AS last
                FROM knowledge_ops_events e JOIN agent_conversation_messages m ON m.id = e.user_message_id
                WHERE """ + " " + where + " GROUP BY m.content ORDER BY " + order + " LIMIT " + limit + " OFFSET " + offset, args.toArray());
    }

    /** 给列表补上智能体名和这轮最新的纠错状态 */
    private List<Map<String, Object>> annotate(List<Map<String, Object>> rows) {
        List<String> msgIds = rows.stream().map(r -> (String) r.get("message_id")).filter(java.util.Objects::nonNull).toList();
        Map<String, String> status = new HashMap<>();
        if (!msgIds.isEmpty()) {
            for (KnowledgeCorrection c : correctionRepository.findByMessageIdIn(msgIds)) {
                if (c.active()) {
                    status.put(c.getMessageId(), c.getStatus());
                }
            }
        }
        Map<String, String> names = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("question", limit(String.valueOf(r.get("question")), 300));
            m.put("count", num(r.get("n")));
            m.put("hits", num(r.get("hits")));
            m.put("topScore", r.get("top"));
            m.put("topQuestion", r.get("top_question"));
            m.put("threshold", r.get("threshold"));
            String agentId = (String) r.get("agent_id");
            m.put("agentId", agentId);
            m.put("agentName", agentId == null ? "" : names.computeIfAbsent(agentId,
                    id -> agentService.getById(id).map(Agent::getName).orElse("")));
            m.put("conversationId", r.get("conversation_id"));
            m.put("messageId", r.get("message_id"));
            m.put("last", r.get("last"));
            Object mid = r.get("message_id");
            if (mid != null && status.containsKey(mid)) {
                m.put("correction", status.get(mid));
            }
            out.add(m);
        }
        return out;
    }

    private List<Map<String, Object>> agentsOf(Scope s) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : s.allAgentIds() == null ? List.<String>of() : s.allAgentIds()) {
            agentService.getById(id).ifPresent(a -> out.add(Map.of("id", a.getId(), "name", a.getName() == null ? "" : a.getName())));
        }
        return out;
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static Double rate(long a, long b) {
        return b <= 0 ? null : Math.round(a * 10000.0 / b) / 10000.0;
    }

    private static String limit(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }
}
