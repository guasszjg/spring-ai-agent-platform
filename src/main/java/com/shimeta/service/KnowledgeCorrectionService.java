package com.shimeta.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversationMessage;
import com.shimeta.model.ConversationDetail;
import com.shimeta.model.FaqDirectSettings;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeCorrection;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.PageResult;
import com.shimeta.rag.dto.CreateFaqRequest;
import com.shimeta.rag.dto.UpdateFaqRequest;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeCorrectionRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.security.CurrentActor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 从对话日志纠错（v2.2 D）。
 * <p>运营人员在「智能体 → 日志 → 会话详情」里选中一轮问答（按助手消息 ID 定位），选择：关联已有 FAQ（把用户问法加为相似问法）、
 * 新建 FAQ、修正已有答案，或标记无需处理。</p>
 * <ul>
 *   <li>查看日志不等于能改知识库：提交要能看到会话和目标知识库，生效要有知识库的修改权限。能改的人提交时可以直接生效。</li>
 *   <li>能写哪个库以这轮链路记下的知识库为准；旧记录没有记下时只列出智能体当前绑定的库，并且必须手动选。</li>
 *   <li>生效时通过 {@link KnowledgeBaseService} 写 FAQ（冲突检查、索引、直答向量照常），并保存改前改后的内容，撤销时按它恢复；
 *       生效后又被别人改过的，撤销前要确认。</li>
 *   <li>问题里的手机号、身份证号、邮箱先打码再保存和填进 FAQ。</li>
 * </ul>
 */
@Service
public class KnowledgeCorrectionService {

    static final int SUGGEST_LIMIT = 5;
    static final int MAX_REPLY_CHARS = 2000;
    static final Set<String> IGNORE_REASONS = Set.of("CHITCHAT", "NOISE", "IRRELEVANT", "OTHER");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)");
    private static final Pattern ID_CARD = Pattern.compile("(?<![0-9Xx])\\d{17}[0-9Xx](?![0-9Xx])");
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

    private final KnowledgeCorrectionRepository repository;
    private final AgentService agentService;
    private final AgentConversationService conversationService;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final KnowledgeFaqRepository faqRepository;
    private final KnowledgeBaseService knowledgeBaseService;
    private final ResourceAuthorizationService authorizationService;
    private final FaqDirectAnswerService faqDirectAnswerService;
    private final FaqAliasService faqAliasService;

    public KnowledgeCorrectionService(KnowledgeCorrectionRepository repository, AgentService agentService,
                                      AgentConversationService conversationService,
                                      KnowledgeBaseRepository knowledgeBaseRepository, KnowledgeFaqRepository faqRepository,
                                      KnowledgeBaseService knowledgeBaseService,
                                      ResourceAuthorizationService authorizationService,
                                      FaqDirectAnswerService faqDirectAnswerService, FaqAliasService faqAliasService) {
        this.repository = repository;
        this.agentService = agentService;
        this.conversationService = conversationService;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.faqRepository = faqRepository;
        this.knowledgeBaseService = knowledgeBaseService;
        this.authorizationService = authorizationService;
        this.faqDirectAnswerService = faqDirectAnswerService;
        this.faqAliasService = faqAliasService;
    }

    public record CreateRequest(String kind, String knowledgeBaseId, String faqId, String aliasText, String question,
                                String answer, String category, String reason, String note, Boolean applyNow) {
    }

    public record ApproveRequest(String aliasText, String question, String answer, String category) {
    }

    /** 选中的一轮问答：用户消息、助手消息和链路 */
    record Turn(Agent agent, String conversationId, AgentConversationMessage user, AgentConversationMessage assistant,
                Evidence evidence) {
    }

    /** 从链路里读出的证据；旧记录没有的字段为 null */
    record Evidence(List<String> knowledgeBaseIds, String knowledgeBaseSource, String faqStep, String faqHitId,
                    String faqMethod, String retrieveStep, String status, String error) {
    }

    // ==================== 日志侧：上下文、提交、列表 ====================

    /** 打开纠错弹窗：问题（已打码）、原回答、当时的证据、可写的知识库、推荐 FAQ、这轮已有的纠错记录 */
    public Map<String, Object> context(String agentId, String conversationId, String messageId, CurrentActor actor) {
        Turn turn = turn(agentId, conversationId, messageId, actor);
        String question = mask(turn.user() == null ? "" : turn.user().getContent());
        List<Map<String, Object>> kbs = candidateKbs(turn, actor);
        List<String> viewableIds = kbs.stream().map(m -> (String) m.get("id")).toList();

        Map<String, Object> v = new LinkedHashMap<>();
        v.put("question", question);
        v.put("reply", limit(turn.assistant().getContent(), MAX_REPLY_CHARS));
        v.put("model", turn.assistant().getModel());
        v.put("createdAt", turn.assistant().getCreatedAt());
        v.put("evidence", evidenceMap(turn.evidence()));
        var deep = com.shimeta.rag.deep.DeepTrace.parse(turn.assistant().getTraceJson());
        if (deep != null) {
            // 原文只给看得到那个知识库的人
            v.put("deep", Map.of("stopReason", deep.stopReason(), "missing", deep.missing(), "conflicts", deep.conflicts(),
                    "evidence", deep.evidence().stream().filter(e -> viewableIds.contains(e.kbId())).toList()));
        }
        v.put("knowledgeBasesRecorded", turn.evidence().knowledgeBaseIds() != null);
        v.put("knowledgeBases", kbs);
        v.put("suggestions", suggestions(viewableIds, question));
        Map<String, Object> hit = hitFaq(turn.evidence(), viewableIds);
        if (hit != null) {
            v.put("hitFaq", hit);
        }
        v.put("defaultKind", hit != null ? KnowledgeCorrection.KIND_FIX_ANSWER : KnowledgeCorrection.KIND_LINK_FAQ);
        v.put("corrections", repository.findByMessageIdOrderByCreatedAtDesc(messageId).stream()
                .map(c -> row(c, false)).toList());
        v.put("maxAliases", faqAliasService.maxAliases());
        return v;
    }

    /** 会话里每轮问答最新的纠错状态（日志详情页给消息打标签） */
    public Map<String, Map<String, Object>> conversationStatus(String agentId, String conversationId, CurrentActor actor) {
        Agent agent = viewableAgent(agentId, actor);
        conversationService.getDetail(agent, actor, conversationId)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在"));
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (KnowledgeCorrection c : repository.findByConversationIdOrderByCreatedAtDesc(conversationId)) {
            out.putIfAbsent(c.getMessageId(), Map.of("id", c.getId(), "kind", c.getKind(), "status", c.getStatus()));
        }
        return out;
    }

    public Map<String, Object> create(String agentId, String conversationId, String messageId, CreateRequest req,
                                      CurrentActor actor) {
        if (req == null || req.kind() == null) {
            throw new IllegalArgumentException("请选择处理方式");
        }
        Turn turn = turn(agentId, conversationId, messageId, actor);
        if (repository.findByMessageIdOrderByCreatedAtDesc(messageId).stream().anyMatch(KnowledgeCorrection::active)) {
            throw new IllegalArgumentException("这轮问答已经有纠错记录，请先处理那一条");
        }
        String kind = req.kind().trim().toUpperCase();
        KnowledgeCorrection c = new KnowledgeCorrection();
        c.setAgentId(turn.agent().getId());
        c.setConversationId(conversationId);
        c.setMessageId(messageId);
        c.setUserMessageId(turn.user() == null ? null : turn.user().getId());
        c.setQuestion(mask(turn.user() == null ? "" : turn.user().getContent()));
        c.setReply(limit(turn.assistant().getContent(), MAX_REPLY_CHARS));
        c.setKind(kind);
        c.setNote(limit(trim(req.note()), 500));
        c.setCreatedBy(actor == null ? null : actor.getUserId());

        if (KnowledgeCorrection.KIND_IGNORE.equals(kind)) {
            String reason = req.reason() == null ? "OTHER" : req.reason().trim().toUpperCase();
            if (!IGNORE_REASONS.contains(reason)) {
                throw new IllegalArgumentException("请选择无需处理的原因");
            }
            c.setReason(reason);
            c.setStatus(KnowledgeCorrection.IGNORED);
            return row(repository.save(c), false);
        }

        String kbId = trim(req.knowledgeBaseId());
        if (kbId == null) {
            throw new IllegalArgumentException("请选择知识库");
        }
        Set<String> allowed = new LinkedHashSet<>();
        for (Map<String, Object> m : candidateKbs(turn, actor)) {
            allowed.add((String) m.get("id"));
        }
        if (!allowed.contains(kbId)) {
            throw new IllegalArgumentException("只能写入这轮问答用到的知识库（并且你有权限查看）");
        }
        c.setKnowledgeBaseId(kbId);
        switch (kind) {
            case KnowledgeCorrection.KIND_LINK_FAQ -> {
                KnowledgeFaq faq = faqOf(kbId, req.faqId(), actor);
                c.setFaqId(faq.getId());
                c.setAliasText(aliasText(req.aliasText() != null ? req.aliasText() : c.getQuestion()));
            }
            case KnowledgeCorrection.KIND_NEW_FAQ -> {
                c.setNewQuestion(required(req.question() != null ? mask(req.question()) : c.getQuestion(), "请填写问题"));
                c.setNewAnswer(required(req.answer(), "请填写正确答案"));
                c.setCategory(limit(trim(req.category()), 100));
            }
            case KnowledgeCorrection.KIND_FIX_ANSWER -> {
                KnowledgeFaq faq = faqOf(kbId, req.faqId(), actor);
                c.setFaqId(faq.getId());
                String answer = required(req.answer(), "请填写修正后的答案");
                if (answer.equals(faq.getAnswer() == null ? "" : faq.getAnswer().strip())) {
                    throw new IllegalArgumentException("答案没有变化");
                }
                c.setNewAnswer(answer);
            }
            default -> throw new IllegalArgumentException("不支持的处理方式: " + kind);
        }
        c.setStatus(KnowledgeCorrection.PENDING);
        c = repository.save(c);
        if (Boolean.TRUE.equals(req.applyNow()) && canManage(kbId, actor)) {
            apply(c, null, actor);
        }
        return row(c, false);
    }

    // ==================== 知识库侧：审核、撤销、复测 ====================

    public PageResult<Map<String, Object>> list(String kbId, String status, int page, int size, CurrentActor actor) {
        viewableKb(kbId, actor);
        String st = status == null || status.isBlank() ? KnowledgeCorrection.PENDING : status.trim().toUpperCase();
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(50, size));
        Page<KnowledgeCorrection> rows = repository.findByKnowledgeBaseIdAndStatusInOrderByCreatedAtDesc(kbId, List.of(st),
                PageRequest.of(p - 1, s));
        Map<String, String> agentNames = new LinkedHashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (KnowledgeCorrection c : rows.getContent()) {
            Map<String, Object> m = row(c, true);
            m.put("agentName", agentNames.computeIfAbsent(c.getAgentId(),
                    id -> agentService.getById(id).map(Agent::getName).orElse("")));
            out.add(m);
        }
        return new PageResult<>(out, (int) rows.getTotalElements(), p, s);
    }

    public long pendingCount(String kbId, CurrentActor actor) {
        viewableKb(kbId, actor);
        return repository.countByKnowledgeBaseIdAndStatus(kbId, KnowledgeCorrection.PENDING);
    }

    /** 审核通过：可以带上审核人改过的文字 */
    public Map<String, Object> approve(String id, ApproveRequest edits, CurrentActor actor) {
        KnowledgeCorrection c = find(id);
        manageableKb(c.getKnowledgeBaseId(), actor);
        if (!KnowledgeCorrection.PENDING.equals(c.getStatus())) {
            throw new IllegalArgumentException("这条纠错已经处理过了");
        }
        apply(c, edits, actor);
        return row(c, true);
    }

    public Map<String, Object> reject(String id, String note, CurrentActor actor) {
        KnowledgeCorrection c = find(id);
        manageableKb(c.getKnowledgeBaseId(), actor);
        if (!KnowledgeCorrection.PENDING.equals(c.getStatus())) {
            throw new IllegalArgumentException("这条纠错已经处理过了");
        }
        c.setStatus(KnowledgeCorrection.REJECTED);
        if (trim(note) != null) {
            c.setNote(limit(note.strip(), 500));
        }
        stamp(c, actor);
        return row(repository.save(c), true);
    }

    /**
     * 撤销已生效的纠错：只撤回这次的改动（删掉加的问法、删掉新建的 FAQ、恢复原答案）。
     * 生效后 FAQ 又被改过时，没有 force 就报错，让人先确认。
     */
    public Map<String, Object> revert(String id, boolean force, CurrentActor actor) {
        KnowledgeCorrection c = find(id);
        String kbId = c.getKnowledgeBaseId();
        manageableKb(kbId, actor);
        if (!KnowledgeCorrection.APPLIED.equals(c.getStatus())) {
            throw new IllegalArgumentException("只有已生效的纠错可以撤销");
        }
        Optional<KnowledgeFaq> faq = c.getFaqId() == null ? Optional.empty()
                : faqRepository.findById(c.getFaqId()).filter(f -> kbId.equals(f.getKnowledgeBaseId()));
        switch (c.getKind()) {
            case KnowledgeCorrection.KIND_LINK_FAQ -> {
                if (faq.isPresent()) {
                    String key = FaqDirectAnswerService.strictKey(c.getAliasText());
                    List<String> aliases = new ArrayList<>(knowledgeBaseService.activeFaqAliases(faq.get().getId()));
                    if (aliases.removeIf(a -> FaqDirectAnswerService.strictKey(a).equals(key))) {
                        UpdateFaqRequest req = new UpdateFaqRequest();
                        req.setAliases(aliases);
                        knowledgeBaseService.updateFaq(kbId, faq.get().getId(), req, actor);
                    }
                }
            }
            case KnowledgeCorrection.KIND_NEW_FAQ -> {
                if (faq.isPresent()) {
                    if (!force && changed(faq.get(), c.getNewQuestion(), c.getNewAnswer())) {
                        throw new ChangedException("这条 FAQ 生效后被改过，撤销会把它整条删掉", faq.get());
                    }
                    knowledgeBaseService.deleteFaq(kbId, faq.get().getId(), actor);
                }
            }
            case KnowledgeCorrection.KIND_FIX_ANSWER -> {
                if (faq.isPresent()) {
                    String before = jsonText(c.getBeforeJson(), "answer");
                    if (before == null) {
                        throw new IllegalArgumentException("没有保存修改前的答案，无法撤销");
                    }
                    if (!force && changed(faq.get(), null, c.getNewAnswer())) {
                        throw new ChangedException("这条 FAQ 的答案生效后又被改过，撤销会恢复成纠错前的答案", faq.get());
                    }
                    UpdateFaqRequest req = new UpdateFaqRequest();
                    req.setAnswer(before);
                    knowledgeBaseService.updateFaq(kbId, faq.get().getId(), req, actor);
                }
            }
            default -> throw new IllegalArgumentException("这类纠错不能撤销");
        }
        c.setStatus(KnowledgeCorrection.REVERTED);
        c.setRevertedBy(actor == null ? null : actor.getUserId());
        c.setRevertedAt(LocalDateTime.now());
        return row(repository.save(c), true);
    }

    /** 重新打开「无需处理」：这轮问答可以重新纠错 */
    public Map<String, Object> reopen(String id, CurrentActor actor) {
        KnowledgeCorrection c = find(id);
        viewableAgent(c.getAgentId(), actor);
        if (!KnowledgeCorrection.IGNORED.equals(c.getStatus())) {
            throw new IllegalArgumentException("只有标记为无需处理的记录可以重新打开");
        }
        c.setStatus(KnowledgeCorrection.REOPENED);
        stamp(c, actor);
        return row(repository.save(c), false);
    }

    /** 立即复测：用这条纠错的问题按智能体当前的直答设置重新匹配一次 FAQ（不调用模型、不写会话） */
    public Map<String, Object> retest(String id, CurrentActor actor) {
        KnowledgeCorrection c = find(id);
        if (c.getKnowledgeBaseId() == null) {
            throw new IllegalArgumentException("这条记录没有关联知识库");
        }
        viewableKb(c.getKnowledgeBaseId(), actor);
        Agent agent = agentService.getById(c.getAgentId()).orElse(null);
        List<String> kbIds = new ArrayList<>();
        if (agent != null && agent.getKnowledgeBaseIds() != null && agent.getKnowledgeBaseIds().contains(c.getKnowledgeBaseId())) {
            kbIds.addAll(agent.getKnowledgeBaseIds());
        } else {
            kbIds.add(c.getKnowledgeBaseId());
        }
        double threshold = agent == null ? 0.92 : FaqDirectSettings.resolve(agent, null).threshold();
        FaqDirectAnswerService.Outcome o = faqDirectAnswerService.match(kbIds, c.getQuestion(), threshold);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("question", c.getQuestion());
        v.put("threshold", threshold);
        v.put("directEnabled", agent != null && FaqDirectSettings.resolve(agent, null).enabled());
        v.put("hit", o.hit());
        v.put("reason", o.reason());
        if (o.hit()) {
            KnowledgeFaq f = o.match().faq();
            v.put("faqId", f.getId());
            v.put("faqQuestion", f.getQuestion());
            v.put("answer", limit(f.getAnswer(), 300));
            v.put("method", o.match().method());
            v.put("similarity", o.match().similarity());
            v.put("targetHit", c.getFaqId() != null && c.getFaqId().equals(f.getId()));
        } else {
            v.put("targetHit", false);
            if (o.topQuestion() != null) {
                v.put("topQuestion", o.topQuestion());
                v.put("topSimilarity", o.topSimilarity());
            }
        }
        return v;
    }

    // ==================== 生效 ====================

    private void apply(KnowledgeCorrection c, ApproveRequest edits, CurrentActor actor) {
        String kbId = c.getKnowledgeBaseId();
        manageableKb(kbId, actor);
        switch (c.getKind()) {
            case KnowledgeCorrection.KIND_LINK_FAQ -> {
                if (edits != null && trim(edits.aliasText()) != null) {
                    c.setAliasText(aliasText(edits.aliasText()));
                }
                KnowledgeFaq faq = faqOf(kbId, c.getFaqId(), actor);
                String key = FaqDirectAnswerService.strictKey(c.getAliasText());
                if (key.equals(FaqDirectAnswerService.strictKey(faq.getQuestion()))) {
                    throw new IllegalArgumentException("这个问法和 FAQ 的标准问相同，不需要再加");
                }
                List<String> before = knowledgeBaseService.activeFaqAliases(faq.getId());
                if (before.stream().anyMatch(a -> FaqDirectAnswerService.strictKey(a).equals(key))) {
                    throw new IllegalArgumentException("这个问法已经是这条 FAQ 的相似问法");
                }
                if (before.size() >= faqAliasService.maxAliases()) {
                    throw new IllegalArgumentException("这条 FAQ 的相似问法已满 " + faqAliasService.maxAliases()
                            + " 个，请先在 FAQ 里删掉不用的");
                }
                List<String> after = new ArrayList<>(before);
                after.add(c.getAliasText());
                UpdateFaqRequest req = new UpdateFaqRequest();
                req.setAliases(after);
                knowledgeBaseService.updateFaq(kbId, faq.getId(), req, actor);
                c.setBeforeJson(json(Map.of("aliases", before)));
                c.setAfterJson(json(Map.of("aliases", after, "added", c.getAliasText())));
            }
            case KnowledgeCorrection.KIND_NEW_FAQ -> {
                if (edits != null) {
                    if (trim(edits.question()) != null) {
                        c.setNewQuestion(mask(edits.question()).strip());
                    }
                    if (trim(edits.answer()) != null) {
                        c.setNewAnswer(edits.answer().strip());
                    }
                    if (trim(edits.category()) != null) {
                        c.setCategory(limit(edits.category().strip(), 100));
                    }
                }
                CreateFaqRequest req = new CreateFaqRequest();
                req.setQuestion(c.getNewQuestion());
                req.setAnswer(c.getNewAnswer());
                if (c.getCategory() != null) {
                    req.setCategory(c.getCategory());
                }
                KnowledgeFaq created = knowledgeBaseService.createFaq(kbId, req, actor);
                c.setFaqId(created.getId());
                c.setAfterJson(json(Map.of("question", c.getNewQuestion(), "answer", c.getNewAnswer())));
            }
            case KnowledgeCorrection.KIND_FIX_ANSWER -> {
                if (edits != null && trim(edits.answer()) != null) {
                    c.setNewAnswer(edits.answer().strip());
                }
                KnowledgeFaq faq = faqOf(kbId, c.getFaqId(), actor);
                String before = faq.getAnswer() == null ? "" : faq.getAnswer();
                UpdateFaqRequest req = new UpdateFaqRequest();
                req.setAnswer(c.getNewAnswer());
                knowledgeBaseService.updateFaq(kbId, faq.getId(), req, actor);
                c.setBeforeJson(json(Map.of("answer", before)));
                c.setAfterJson(json(Map.of("answer", c.getNewAnswer())));
            }
            default -> throw new IllegalArgumentException("这类纠错不需要生效");
        }
        c.setStatus(KnowledgeCorrection.APPLIED);
        stamp(c, actor);
        repository.save(c);
    }

    /** 撤销时发现 FAQ 生效后被改过：带上现在的内容给前端对比，确认后带 force 重试 */
    public static class ChangedException extends IllegalArgumentException {
        private final String currentQuestion;
        private final String currentAnswer;

        ChangedException(String message, KnowledgeFaq faq) {
            super(message);
            this.currentQuestion = faq.getQuestion();
            this.currentAnswer = faq.getAnswer();
        }

        public Map<String, Object> current() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("question", currentQuestion);
            m.put("answer", currentAnswer);
            return m;
        }
    }

    // ==================== 内部 ====================

    private Turn turn(String agentId, String conversationId, String messageId, CurrentActor actor) {
        Agent agent = viewableAgent(agentId, actor);
        ConversationDetail detail = conversationService.getDetail(agent, actor, conversationId)
                .orElseThrow(() -> new IllegalArgumentException("会话不存在"));
        List<AgentConversationMessage> msgs = detail.getMessages();
        for (int i = 0; i < msgs.size(); i++) {
            AgentConversationMessage m = msgs.get(i);
            if (messageId != null && messageId.equals(m.getId())) {
                if (!"assistant".equals(m.getRole())) {
                    throw new IllegalArgumentException("请选择智能体的回答");
                }
                AgentConversationMessage user = null;
                for (int j = i - 1; j >= 0; j--) {
                    if ("user".equals(msgs.get(j).getRole())) {
                        user = msgs.get(j);
                        break;
                    }
                    if ("assistant".equals(msgs.get(j).getRole())) {
                        break;
                    }
                }
                if (user == null || user.getContent() == null || user.getContent().isBlank()) {
                    throw new IllegalArgumentException("找不到这条回答对应的用户问题");
                }
                return new Turn(agent, conversationId, user, m, evidence(m.getTraceJson()));
            }
        }
        throw new IllegalArgumentException("消息不存在");
    }

    static Evidence evidence(String traceJson) {
        if (traceJson == null || traceJson.isBlank()) {
            return new Evidence(null, null, null, null, null, null, null, null);
        }
        try {
            JsonNode t = JSON.readTree(traceJson);
            List<String> kbIds = null;
            if (t.has("knowledgeBaseIds") && t.get("knowledgeBaseIds").isArray()) {
                kbIds = new ArrayList<>();
                for (JsonNode n : t.get("knowledgeBaseIds")) {
                    kbIds.add(n.asText());
                }
            }
            String faqStep = null;
            String faqHit = null;
            String faqMethod = null;
            String retrieve = null;
            for (JsonNode s : t.path("steps")) {
                String stage = s.path("stage").asText();
                if ("FAQ_DIRECT".equals(stage)) {
                    faqStep = text(s, "summary");
                    faqHit = text(s.path("detail"), "faqId");
                    faqMethod = text(s.path("detail"), "method");
                } else if ("KB_RETRIEVE".equals(stage) && retrieve == null) {
                    retrieve = text(s, "summary");
                }
            }
            return new Evidence(kbIds, text(t, "knowledgeBaseSource"), faqStep, faqHit, faqMethod, retrieve,
                    text(t, "status"), text(t, "error"));
        } catch (Exception e) {
            return new Evidence(null, null, null, null, null, null, null, null);
        }
    }

    private static Map<String, Object> evidenceMap(Evidence e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("knowledgeBaseSource", e.knowledgeBaseSource());
        m.put("faqDirect", e.faqStep());
        m.put("faqMethod", e.faqMethod());
        m.put("retrieve", e.retrieveStep());
        m.put("status", e.status());
        m.put("error", e.error());
        return m;
    }

    /** 可写入的知识库：链路记下的（旧记录用智能体当前绑定的），只留自建知识库和自己能看到的 */
    private List<Map<String, Object>> candidateKbs(Turn turn, CurrentActor actor) {
        List<String> ids = turn.evidence().knowledgeBaseIds() != null ? turn.evidence().knowledgeBaseIds()
                : turn.agent().getKnowledgeBaseIds() == null ? List.of() : turn.agent().getKnowledgeBaseIds();
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : new LinkedHashSet<>(ids)) {
            if (id == null || id.isBlank()) {
                continue;
            }
            KnowledgeBase kb = knowledgeBaseRepository.findById(id.trim()).orElse(null);
            if (kb == null || "DIFY".equalsIgnoreCase(kb.getProvider())
                    || actor == null || !authorizationService.canViewKnowledgeBase(actor, kb)) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", kb.getId());
            m.put("name", kb.getName());
            m.put("canManage", authorizationService.canManageKnowledgeBase(actor, kb));
            out.add(m);
        }
        return out;
    }

    private List<Map<String, Object>> suggestions(List<String> kbIds, String question) {
        if (kbIds.isEmpty() || question.isBlank()) {
            return List.of();
        }
        Map<String, String> kbNames = new LinkedHashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (FaqDirectAnswerService.Suggestion s : faqDirectAnswerService.suggest(kbIds, question, SUGGEST_LIMIT)) {
            KnowledgeFaq f = s.faq();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("faqId", f.getId());
            m.put("knowledgeBaseId", f.getKnowledgeBaseId());
            m.put("knowledgeBaseName", kbNames.computeIfAbsent(f.getKnowledgeBaseId(),
                    id -> knowledgeBaseRepository.findById(id).map(KnowledgeBase::getName).orElse("")));
            m.put("question", f.getQuestion());
            m.put("answer", f.getAnswer());
            m.put("score", s.score());
            if (!Objects.equals(s.matchedQuestion(), f.getQuestion())) {
                m.put("matchedQuestion", s.matchedQuestion());
            }
            out.add(m);
        }
        return out;
    }

    private Map<String, Object> hitFaq(Evidence e, List<String> viewableKbIds) {
        if (e.faqHitId() == null) {
            return null;
        }
        return faqRepository.findById(e.faqHitId())
                .filter(f -> viewableKbIds.contains(f.getKnowledgeBaseId()))
                .map(f -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("faqId", f.getId());
                    m.put("knowledgeBaseId", f.getKnowledgeBaseId());
                    m.put("question", f.getQuestion());
                    m.put("answer", f.getAnswer());
                    m.put("method", e.faqMethod());
                    return m;
                }).orElse(null);
    }

    private Map<String, Object> row(KnowledgeCorrection c, boolean withFaq) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.getId());
        m.put("agentId", c.getAgentId());
        m.put("conversationId", c.getConversationId());
        m.put("messageId", c.getMessageId());
        m.put("kind", c.getKind());
        m.put("status", c.getStatus());
        m.put("question", c.getQuestion());
        m.put("reply", c.getReply());
        m.put("knowledgeBaseId", c.getKnowledgeBaseId());
        m.put("faqId", c.getFaqId());
        m.put("aliasText", c.getAliasText());
        m.put("newQuestion", c.getNewQuestion());
        m.put("newAnswer", c.getNewAnswer());
        m.put("category", c.getCategory());
        m.put("reason", c.getReason());
        m.put("note", c.getNote());
        m.put("createdAt", c.getCreatedAt());
        m.put("reviewedAt", c.getReviewedAt());
        m.put("revertedAt", c.getRevertedAt());
        String before = jsonText(c.getBeforeJson(), "answer");
        if (before != null) {
            m.put("beforeAnswer", before);
        }
        if (withFaq && c.getFaqId() != null) {
            faqRepository.findById(c.getFaqId()).ifPresentOrElse(f -> {
                m.put("faqQuestion", f.getQuestion());
                m.put("faqAnswer", f.getAnswer());
                m.put("faqAliasCount", knowledgeBaseService.activeFaqAliases(f.getId()).size());
            }, () -> m.put("faqMissing", true));
        }
        return m;
    }

    private KnowledgeFaq faqOf(String kbId, String faqId, CurrentActor actor) {
        if (faqId == null || faqId.isBlank()) {
            throw new IllegalArgumentException("请选择 FAQ");
        }
        return knowledgeBaseService.getFaq(kbId, faqId.trim(), actor);
    }

    private static boolean changed(KnowledgeFaq faq, String question, String answer) {
        if (question != null && !question.strip().equals(faq.getQuestion() == null ? "" : faq.getQuestion().strip())) {
            return true;
        }
        return answer != null && !answer.strip().equals(faq.getAnswer() == null ? "" : faq.getAnswer().strip());
    }

    private KnowledgeCorrection find(String id) {
        return repository.findById(id).orElseThrow(() -> new IllegalArgumentException("纠错记录不存在"));
    }

    private Agent viewableAgent(String agentId, CurrentActor actor) {
        Agent agent = agentService.getById(agentId).orElseThrow(() -> new IllegalArgumentException("智能体不存在"));
        if (actor == null || !authorizationService.canViewAgent(actor, agent)) {
            throw new IllegalStateException("权限不足：无法查看该智能体的日志");
        }
        return agent;
    }

    private KnowledgeBase viewableKb(String kbId, CurrentActor actor) {
        KnowledgeBase kb = kbId == null ? null : knowledgeBaseRepository.findById(kbId).orElse(null);
        if (kb == null) {
            throw new IllegalArgumentException("知识库不存在");
        }
        if (actor == null || !authorizationService.canViewKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权查看该知识库");
        }
        return kb;
    }

    private void manageableKb(String kbId, CurrentActor actor) {
        if (!canManage(kbId, actor)) {
            throw new IllegalStateException("权限不足：您无权修改该知识库，请联系知识库负责人审核");
        }
    }

    private boolean canManage(String kbId, CurrentActor actor) {
        KnowledgeBase kb = kbId == null ? null : knowledgeBaseRepository.findById(kbId).orElse(null);
        return kb != null && actor != null && authorizationService.canManageKnowledgeBase(actor, kb);
    }

    private static void stamp(KnowledgeCorrection c, CurrentActor actor) {
        c.setReviewedBy(actor == null ? null : actor.getUserId());
        c.setReviewedAt(LocalDateTime.now());
    }

    private static String aliasText(String raw) {
        String t = FaqAliasService.clean(mask(raw == null ? "" : raw));
        if (t.length() < 2) {
            throw new IllegalArgumentException("问法太短");
        }
        if (t.length() > FaqAliasService.MAX_ALIAS_LENGTH) {
            throw new IllegalArgumentException("问法最多 " + FaqAliasService.MAX_ALIAS_LENGTH + " 字");
        }
        return t;
    }

    /** 手机号只留前 3 后 4 位，身份证号、邮箱整段替换 */
    static String mask(String text) {
        if (text == null) {
            return "";
        }
        String t = ID_CARD.matcher(text).replaceAll("[身份证号]");
        t = PHONE.matcher(t).replaceAll("$1****$2");
        t = EMAIL.matcher(t).replaceAll("[邮箱]");
        return t.strip();
    }

    private static String required(String v, String message) {
        String t = trim(v);
        if (t == null) {
            throw new IllegalArgumentException(message);
        }
        return t;
    }

    private static String trim(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }

    private static String limit(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n == null ? null : n.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String json(Object v) {
        try {
            return JSON.writeValueAsString(v);
        } catch (Exception e) {
            return null;
        }
    }

    private static String jsonText(String json, String field) {
        if (json == null) {
            return null;
        }
        try {
            return text(JSON.readTree(json), field);
        } catch (Exception e) {
            return null;
        }
    }
}
