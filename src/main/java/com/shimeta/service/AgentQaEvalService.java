package com.shimeta.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.Agent;
import com.shimeta.model.AgentQaCase;
import com.shimeta.model.AgentQaResult;
import com.shimeta.model.AgentQaRun;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.ChatResponse;
import com.shimeta.model.FaqDirectSettings;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeCorrection;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.repository.AgentQaCaseRepository;
import com.shimeta.repository.AgentQaResultRepository;
import com.shimeta.repository.AgentQaRunRepository;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeCorrectionRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.security.CurrentActor;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 智能体端到端问答评测（v2.2 F）。
 * <ul>
 *   <li>题目按智能体管理：手工、Excel、从 FAQ 生成、从已生效的日志纠错加入。同一个标准问的问法用「分组」归在一起，
 *       「保留问法」是没录进 FAQ 的说法，单独统计，避免把录入成功当成泛化成功。</li>
 *   <li>两种模式：MATCH 只测 FAQ 匹配（不调用模型、不花钱）；FULL 走完整问答（复用线上 {@link AiChatService}，
 *       不写会话、不计调用统计；外部工具和 MCP 一律不调用，避免触发设备动作）。</li>
 *   <li>每次运行把题目和配置写成快照；运行前后知识或配置变了会标出「漂移」，与基线比较时提示不可直接比。</li>
 *   <li>判定只用确定性规则：路径、指定 / 禁止的 FAQ、必含 / 禁止事实、媒体。没有可判定的期望记为「待复核」；
 *       超时和异常记为「异常」，都不算通过。</li>
 * </ul>
 */
@Service
public class AgentQaEvalService {

    private static final Logger log = LoggerFactory.getLogger(AgentQaEvalService.class);
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    static final int MAX_CASES = 500;
    static final int CALL_TIMEOUT_SECONDS = 120;
    static final int EST_TOKENS_PER_CALL = 1500;
    static final String PENDING = "PENDING";
    static final String PATH_FAQ = "FAQ";
    static final String PATH_FAQ_MISS = "FAQ_MISS";
    static final String PATH_MODEL = "MODEL";
    static final List<String> REFUSAL_MARKERS = List.of("无法确认", "没有找到", "未找到", "暂无", "不清楚", "无法回答",
            "抱歉", "不确定", "没有相关", "无法提供", "请咨询");
    static final Set<String> PATHS = Set.of(AgentQaCase.PATH_ANY, AgentQaCase.PATH_FAQ, AgentQaCase.PATH_NOT_FAQ,
            AgentQaCase.PATH_REFUSE);
    static final Set<String> MEDIA = Set.of("ANY", "YES", "NO");

    private final AgentQaCaseRepository caseRepository;
    private final AgentQaRunRepository runRepository;
    private final AgentQaResultRepository resultRepository;
    private final AgentService agentService;
    private final ResourceAuthorizationService authorizationService;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final KnowledgeFaqRepository faqRepository;
    private final KnowledgeBaseService knowledgeBaseService;
    private final FaqDirectAnswerService faqDirectAnswerService;
    private final FaqAliasService faqAliasService;
    private final KnowledgeCorrectionRepository correctionRepository;
    private AiChatService aiChatService;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "agent-qa-eval");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService callExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "agent-qa-eval-call");
        t.setDaemon(true);
        return t;
    });
    /** 是否立即派发到后台线程；单元测试里关掉，手动调 run */
    boolean dispatch = true;

    public AgentQaEvalService(AgentQaCaseRepository caseRepository, AgentQaRunRepository runRepository,
                              AgentQaResultRepository resultRepository, AgentService agentService,
                              ResourceAuthorizationService authorizationService,
                              KnowledgeBaseRepository knowledgeBaseRepository, KnowledgeFaqRepository faqRepository,
                              KnowledgeBaseService knowledgeBaseService, FaqDirectAnswerService faqDirectAnswerService,
                              FaqAliasService faqAliasService, KnowledgeCorrectionRepository correctionRepository) {
        this.caseRepository = caseRepository;
        this.runRepository = runRepository;
        this.resultRepository = resultRepository;
        this.agentService = agentService;
        this.authorizationService = authorizationService;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.faqRepository = faqRepository;
        this.knowledgeBaseService = knowledgeBaseService;
        this.faqDirectAnswerService = faqDirectAnswerService;
        this.faqAliasService = faqAliasService;
        this.correctionRepository = correctionRepository;
    }

    private LlmGatewayService gatewayService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setGatewayService(LlmGatewayService gatewayService) {
        this.gatewayService = gatewayService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAiChatService(AiChatService aiChatService) {
        this.aiChatService = aiChatService;
    }

    public record CaseRequest(String question, String groupName, Boolean holdout, List<String> knowledgeBaseIds,
                              String expectPath, String expectFaqId, List<String> forbidFaqIds, List<String> mustContain,
                              List<String> mustNotContain, String expectMedia, String note, Boolean enabled,
                              String category, List<String> expectedIds, Boolean allowRefusal) {
        public CaseRequest(String question, String groupName, Boolean holdout, List<String> knowledgeBaseIds,
                           String expectPath, String expectFaqId, List<String> forbidFaqIds, List<String> mustContain,
                           List<String> mustNotContain, String expectMedia, String note, Boolean enabled) {
            this(question, groupName, holdout, knowledgeBaseIds, expectPath, expectFaqId, forbidFaqIds, mustContain,
                    mustNotContain, expectMedia, note, enabled, null, null, null);
        }
    }

    /** 基线对比：一组题按旧的两种知识库调用方式各跑 repeats 次 */
    public record BaselineRequest(String groupName, Integer repeats) {
    }

    static final List<String> CATEGORIES = List.of("SIMPLE", "COMPOUND", "ENUM", "MISSING", "CONFLICT", "ACCESS");

    public record FromFaqRequest(String knowledgeBaseId, Boolean includeAliases, Integer limit) {
    }

    public record StartRequest(String mode, String label) {
    }

    record Check(String name, boolean ok, String detail) {
    }

    // ==================== 题目 ====================

    public List<Map<String, Object>> listCases(String agentId, CurrentActor actor) {
        viewable(agentId, actor);
        return caseRepository.findByAgentIdOrderByCreatedAtAsc(agentId).stream().map(AgentQaEvalService::caseView).toList();
    }

    public Map<String, Object> createCase(String agentId, CaseRequest req, CurrentActor actor) {
        Agent agent = manageable(agentId, actor);
        if (caseRepository.countByAgentId(agentId) >= MAX_CASES) {
            throw new IllegalArgumentException("每个智能体最多 " + MAX_CASES + " 道题");
        }
        AgentQaCase c = new AgentQaCase();
        c.setAgentId(agent.getId());
        c.setCreatedBy(actor == null ? null : actor.getUserId());
        apply(c, req, agent, actor);
        return caseView(caseRepository.save(c));
    }

    public Map<String, Object> updateCase(String agentId, String caseId, CaseRequest req, CurrentActor actor) {
        Agent agent = manageable(agentId, actor);
        AgentQaCase c = caseRepository.findById(caseId).filter(x -> agentId.equals(x.getAgentId()))
                .orElseThrow(() -> new IllegalArgumentException("题目不存在"));
        apply(c, req, agent, actor);
        return caseView(caseRepository.save(c));
    }

    public int deleteCases(String agentId, Collection<String> ids, CurrentActor actor) {
        manageable(agentId, actor);
        int n = 0;
        for (AgentQaCase c : caseRepository.findAllById(ids == null ? List.of() : ids)) {
            if (agentId.equals(c.getAgentId())) {
                caseRepository.delete(c);
                n++;
            }
        }
        return n;
    }

    /** 从智能体绑定的某个知识库的 FAQ 生成「应直答这条 FAQ」的题目；可带上已审核的相似问法，同一条 FAQ 归一组 */
    public Map<String, Object> fromFaq(String agentId, FromFaqRequest req, CurrentActor actor) {
        Agent agent = manageable(agentId, actor);
        String kbId = req == null ? null : trim(req.knowledgeBaseId());
        if (kbId == null || agent.getKnowledgeBaseIds() == null || !agent.getKnowledgeBaseIds().contains(kbId)) {
            throw new IllegalArgumentException("请选择智能体绑定的知识库");
        }
        KnowledgeBase kb = viewableKb(kbId, actor);
        if ("DIFY".equalsIgnoreCase(kb.getProvider())) {
            throw new IllegalArgumentException("Dify 知识库没有 FAQ");
        }
        int limit = req.limit() == null ? 100 : Math.max(1, Math.min(MAX_CASES, req.limit()));
        boolean withAliases = Boolean.TRUE.equals(req.includeAliases());
        Set<String> existing = existingKeys(agentId);
        long room = MAX_CASES - caseRepository.countByAgentId(agentId);
        Map<String, List<String>> aliases = withAliases ? faqAliasService.activeAliasesOf(kbId) : Map.of();
        int created = 0;
        int skipped = 0;
        int faqs = 0;
        for (KnowledgeFaq f : faqRepository.findEnabledByKnowledgeBaseIds(List.of(kbId))) {
            if (faqs >= limit || created >= room) {
                break;
            }
            if (f.getQuestion() == null || f.getQuestion().isBlank()) {
                continue;
            }
            faqs++;
            List<String> qs = new ArrayList<>();
            qs.add(f.getQuestion().strip());
            qs.addAll(aliases.getOrDefault(f.getId(), List.of()));
            for (String q : qs) {
                if (created >= room) {
                    break;
                }
                if (!existing.add(FaqDirectAnswerService.strictKey(q))) {
                    skipped++;
                    continue;
                }
                AgentQaCase c = new AgentQaCase();
                c.setAgentId(agentId);
                c.setQuestion(q);
                c.setGroupName(limit(f.getQuestion().strip(), 200));
                c.setExpectPath(AgentQaCase.PATH_FAQ);
                c.setExpectFaqId(f.getId());
                c.setSource("FAQ");
                c.setSourceRef(f.getId());
                c.setCreatedBy(actor == null ? null : actor.getUserId());
                c.setUpdatedAt(LocalDateTime.now());
                caseRepository.save(c);
                created++;
            }
        }
        return Map.of("created", created, "skipped", skipped);
    }

    /** 把已生效的日志纠错加入评测：问题是纠错时用户的问法，期望直答那条 FAQ */
    public Map<String, Object> fromCorrection(String correctionId, CurrentActor actor) {
        KnowledgeCorrection k = correctionRepository.findById(correctionId)
                .orElseThrow(() -> new IllegalArgumentException("纠错记录不存在"));
        if (!KnowledgeCorrection.APPLIED.equals(k.getStatus()) || k.getFaqId() == null) {
            throw new IllegalArgumentException("只有已生效的纠错可以加入评测");
        }
        Agent agent = manageable(k.getAgentId(), actor);
        if (caseRepository.countByAgentId(agent.getId()) >= MAX_CASES) {
            throw new IllegalArgumentException("每个智能体最多 " + MAX_CASES + " 道题");
        }
        if (existingKeys(agent.getId()).contains(FaqDirectAnswerService.strictKey(k.getQuestion()))) {
            throw new IllegalArgumentException("评测里已经有这道题");
        }
        AgentQaCase c = new AgentQaCase();
        c.setAgentId(agent.getId());
        c.setQuestion(k.getQuestion());
        faqRepository.findById(k.getFaqId()).ifPresent(f -> c.setGroupName(limit(f.getQuestion(), 200)));
        c.setExpectPath(AgentQaCase.PATH_FAQ);
        c.setExpectFaqId(k.getFaqId());
        c.setSource("CORRECTION");
        c.setSourceRef(k.getId());
        c.setNote("来自日志纠错");
        c.setCreatedBy(actor == null ? null : actor.getUserId());
        c.setUpdatedAt(LocalDateTime.now());
        return caseView(caseRepository.save(c));
    }

    static final String[] HEADERS = {"问题", "分组", "保留问法", "期望路径", "期望 FAQ ID", "禁止 FAQ ID", "必含事实", "禁止事实",
            "期望媒体", "备注", "类别", "期望条目", "允许拒答"};

    public byte[] template() {
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet sheet = wb.createSheet("评测题目");
            Row head = sheet.createRow(0);
            for (int i = 0; i < HEADERS.length; i++) {
                head.createCell(i).setCellValue(HEADERS[i]);
                sheet.setColumnWidth(i, i == 0 || i >= 6 ? 30 * 256 : 14 * 256);
            }
            String[][] rows = {
                    {"消费1元积几分？", "积分规则", "否", "应直答", "", "", "1 分", "", "不限", "标准问"},
                    {"花一块钱能积多少分", "积分规则", "是", "应直答", "", "", "1 分", "", "不限", "保留问法：没录进 FAQ"},
                    {"消费10元积几分？", "积分规则", "否", "不应直答", "", "", "", "积1分", "不限", "反例：金额不同"},
                    {"海奈儿在哪", "", "否", "应拒答", "", "", "", "B1|地铁", "无", "商场里没有这家店"}};
            for (int r = 0; r < rows.length; r++) {
                Row row = sheet.createRow(r + 1);
                for (int i = 0; i < rows[r].length; i++) {
                    row.createCell(i).setCellValue(rows[r][i]);
                }
            }
            Sheet help = wb.createSheet("说明");
            String[] lines = {"问题必填，其他可空。", "期望路径：不限 / 应直答 / 不应直答 / 应拒答。",
                    "必含事实、禁止事实：多个用换行或分号分隔；一项里用 | 分隔几种说法，命中任一即可。",
                    "期望媒体：不限 / 有 / 无（图片或视频）。", "保留问法：是 / 否。没录进 FAQ 的说法填「是」，单独统计。",
                    "期望 FAQ ID、禁止 FAQ ID：在 FAQ 列表里复制，多个用换行或分号分隔。"};
            for (int i = 0; i < lines.length; i++) {
                help.createRow(i).createCell(0).setCellValue(lines[i]);
            }
            help.setColumnWidth(0, 80 * 256);
            wb.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("生成模板失败: " + e.getMessage());
        }
    }

    /** Excel 导入：逐行校验，出错的行报告行号和原因，其他行照常导入 */
    public Map<String, Object> importCases(String agentId, InputStream in, CurrentActor actor) {
        Agent agent = manageable(agentId, actor);
        List<Map<String, Object>> errors = new ArrayList<>();
        int created = 0;
        int skipped = 0;
        Set<String> existing = existingKeys(agentId);
        long room = MAX_CASES - caseRepository.countByAgentId(agentId);
        java.io.BufferedInputStream buffered = new java.io.BufferedInputStream(in);
        if (looksLikeJson(buffered)) {
            return importJson(agent, buffered, existing, room, actor);
        }
        try (Workbook wb = WorkbookFactory.create(buffered)) {
            Sheet sheet = wb.getSheetAt(0);
            DataFormatter fmt = new DataFormatter();
            Map<String, Integer> col = new HashMap<>();
            Row head = sheet.getRow(sheet.getFirstRowNum());
            if (head == null) {
                throw new IllegalArgumentException("表格是空的");
            }
            for (Cell cell : head) {
                col.put(fmt.formatCellValue(cell).replace(" ", "").trim(), cell.getColumnIndex());
            }
            if (!col.containsKey("问题")) {
                throw new IllegalArgumentException("第一行要有「问题」列，请用模板");
            }
            for (int r = sheet.getFirstRowNum() + 1; r <= sheet.getLastRowNum(); r++) {
                Row row = sheet.getRow(r);
                String q = cell(row, col, "问题", fmt);
                if (q == null) {
                    continue;
                }
                if (created >= room) {
                    errors.add(Map.of("row", r + 1, "message", "已达 " + MAX_CASES + " 道题上限"));
                    break;
                }
                if (!existing.add(FaqDirectAnswerService.strictKey(q))) {
                    skipped++;
                    continue;
                }
                try {
                    CaseRequest req = new CaseRequest(q, cell(row, col, "分组", fmt),
                            "是".equals(cell(row, col, "保留问法", fmt)), null,
                            pathOf(cell(row, col, "期望路径", fmt)), cell(row, col, "期望FAQID", fmt),
                            split(cell(row, col, "禁止FAQID", fmt)), split(cell(row, col, "必含事实", fmt)),
                            split(cell(row, col, "禁止事实", fmt)), mediaOf(cell(row, col, "期望媒体", fmt)),
                            cell(row, col, "备注", fmt), true, cell(row, col, "类别", fmt),
                            split(cell(row, col, "期望条目", fmt)), "是".equals(cell(row, col, "允许拒答", fmt)));
                    AgentQaCase c = new AgentQaCase();
                    c.setAgentId(agentId);
                    c.setSource("EXCEL");
                    c.setCreatedBy(actor == null ? null : actor.getUserId());
                    apply(c, req, agent, actor);
                    caseRepository.save(c);
                    created++;
                } catch (IllegalArgumentException e) {
                    errors.add(Map.of("row", r + 1, "message", e.getMessage()));
                }
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("读取 Excel 失败: " + e.getMessage());
        }
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("created", created);
        v.put("skipped", skipped);
        v.put("errors", errors);
        return v;
    }

    private static boolean looksLikeJson(java.io.BufferedInputStream in) {
        try {
            in.mark(8);
            byte[] head = in.readNBytes(4);
            in.reset();
            String s = new String(head, StandardCharsets.UTF_8).replace("\uFEFF", "").strip();
            return s.startsWith("{") || s.startsWith("[");
        } catch (java.io.IOException e) {
            return false;
        }
    }

    /** JSON 题组：{"group": "…", "questions": [{category, question, mustContain, mustNotContain, expectedIds, …}]} */
    private Map<String, Object> importJson(Agent agent, InputStream in, Set<String> existing, long room, CurrentActor actor) {
        JsonNode root;
        try {
            root = JSON.readTree(in);
        } catch (Exception e) {
            throw new IllegalArgumentException("读取 JSON 失败: " + e.getMessage());
        }
        String group = trim(root.path("group").asText(null));
        JsonNode list = root.isArray() ? root : root.path("questions");
        if (!list.isArray() || list.isEmpty()) {
            throw new IllegalArgumentException("JSON 里要有 questions 数组");
        }
        List<Map<String, Object>> errors = new ArrayList<>();
        int created = 0;
        int skipped = 0;
        int n = 0;
        for (JsonNode q : list) {
            n++;
            String question = trim(q.path("question").asText(null));
            if (question == null) {
                continue;
            }
            if (created >= room) {
                errors.add(Map.of("row", n, "message", "已达 " + MAX_CASES + " 道题上限"));
                break;
            }
            if (!existing.add(FaqDirectAnswerService.strictKey(question))) {
                skipped++;
                continue;
            }
            try {
                CaseRequest req = new CaseRequest(question, q.hasNonNull("group") ? q.get("group").asText() : group,
                        false, null, q.path("expectPath").asText("ANY"), null, List.of(), texts(q.path("mustContain")),
                        texts(q.path("mustNotContain")), "ANY", trim(q.path("note").asText(null)), true,
                        q.path("category").asText(null), texts(q.path("expectedIds")), q.path("allowRefusal").asBoolean(false));
                AgentQaCase c = new AgentQaCase();
                c.setAgentId(agent.getId());
                c.setSource("JSON");
                c.setCreatedBy(actor == null ? null : actor.getUserId());
                apply(c, req, agent, actor);
                caseRepository.save(c);
                created++;
            } catch (IllegalArgumentException e) {
                errors.add(Map.of("row", n, "message", e.getMessage()));
            }
        }
        return Map.of("created", created, "skipped", skipped, "errors", errors);
    }

    private static List<String> texts(JsonNode node) {
        List<String> out = new ArrayList<>();
        node.forEach(x -> out.add(x.asText()));
        return out;
    }

    // ==================== 运行 ====================

    public Map<String, Object> estimate(String agentId, String mode, CurrentActor actor) {
        Agent agent = manageable(agentId, actor);
        String m = mode(mode);
        long count = caseRepository.findByAgentIdOrderByCreatedAtAsc(agentId).stream()
                .filter(c -> !Boolean.FALSE.equals(c.getEnabled())).count();
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("mode", m);
        v.put("count", count);
        v.put("max", MAX_CASES);
        FaqDirectSettings.Effective s = FaqDirectSettings.resolve(agent, null);
        v.put("faqDirectEnabled", s.enabled());
        v.put("threshold", s.threshold());
        if (AgentQaRun.MODE_FULL.equals(m)) {
            v.put("maxModelCalls", count);
            v.put("estimatedTokens", count * EST_TOKENS_PER_CALL);
            v.put("model", agent.getModelName());
            v.put("skippedTools", toolsSplit(agent.getToolsConfig())[1]);
        }
        v.put("running", !runRepository.findByAgentIdAndStatusIn(agentId,
                List.of(AgentQaRun.QUEUED, AgentQaRun.RUNNING)).isEmpty());
        return v;
    }

    public Map<String, Object> start(String agentId, StartRequest req, CurrentActor actor) {
        Agent agent = manageable(agentId, actor);
        String mode = mode(req == null ? null : req.mode());
        if (!runRepository.findByAgentIdAndStatusIn(agentId, List.of(AgentQaRun.QUEUED, AgentQaRun.RUNNING)).isEmpty()) {
            throw new IllegalArgumentException("这个智能体正在评测，请等它完成或先停止");
        }
        if (AgentQaRun.MODE_FULL.equals(mode) && aiChatService == null) {
            throw new IllegalStateException("完整问答评测不可用");
        }
        List<AgentQaCase> cases = caseRepository.findByAgentIdOrderByCreatedAtAsc(agentId).stream()
                .filter(c -> !Boolean.FALSE.equals(c.getEnabled())).limit(MAX_CASES).toList();
        if (cases.isEmpty()) {
            throw new IllegalArgumentException("还没有启用的题目");
        }
        return runView(createRun(agent, mode, trim(req == null ? null : req.label()), cases, null, null, actor), null);
    }

    private com.shimeta.feature.FeatureGate featureGate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setFeatureGate(com.shimeta.feature.FeatureGate featureGate) {
        this.featureGate = featureGate;
    }

    public Map<String, Object> startBaseline(String agentId, BaselineRequest req, CurrentActor actor) {
        Agent agent = manageable(agentId, actor);
        if (aiChatService == null) {
            throw new IllegalStateException("完整问答评测不可用");
        }
        if (!runRepository.findByAgentIdAndStatusIn(agentId, List.of(AgentQaRun.QUEUED, AgentQaRun.RUNNING)).isEmpty()) {
            throw new IllegalArgumentException("这个智能体正在评测，请等它完成或先停止");
        }
        String group = trim(req == null ? null : req.groupName());
        int repeats = req == null || req.repeats() == null ? 3 : Math.max(1, Math.min(3, req.repeats()));
        List<AgentQaCase> cases = caseRepository.findByAgentIdOrderByCreatedAtAsc(agentId).stream()
                .filter(c -> !Boolean.FALSE.equals(c.getEnabled()))
                .filter(c -> group == null || group.equals(c.getGroupName()))
                .limit(MAX_CASES).toList();
        if (cases.isEmpty()) {
            throw new IllegalArgumentException("这个分组里没有启用的题目");
        }
        boolean tools = gatewayService == null || gatewayService.resolveAgentRoute(com.shimeta.model.AgentRouteChoice.of(agent))
                .map(r -> LlmGatewayService.supportsTools(r.route().primary())).orElse(false);
        List<String> modes = new java.util.ArrayList<>(tools
                ? List.of(Agent.KNOWLEDGE_PRE_RETRIEVE, Agent.KNOWLEDGE_AGENTIC)
                : List.of(Agent.KNOWLEDGE_PRE_RETRIEVE));
        if (featureGate != null && featureGate.enabled(com.shimeta.feature.FeatureGate.DEEP_RETRIEVAL)) {
            modes.add(Agent.KNOWLEDGE_VERIFIED);
        }
        String batch = "bl-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        for (String km : modes) {
            for (int i = 1; i <= repeats; i++) {
                String label = "基线 " + (group == null ? "全部题" : group) + " · "
                        + AgentQaBaseline.modeName(km) + " · 第 " + i + " 次";
                createRun(agent, AgentQaRun.MODE_FULL, label, cases, batch, km, actor);
            }
        }
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("batchId", batch);
        v.put("runs", modes.size() * repeats);
        v.put("cases", cases.size());
        v.put("agenticSkipped", !tools);
        return v;
    }

    /** 一个批次的对比：逐题（每种方式几次里过了几次）和每种方式的汇总 */
    public Map<String, Object> baselineReport(String agentId, String batchId, CurrentActor actor) {
        viewable(agentId, actor);
        List<AgentQaRun> runs = runRepository.findByAgentIdAndBatchIdOrderByCreatedAtAsc(agentId, batchId);
        if (runs.isEmpty()) {
            throw new IllegalArgumentException("基线记录不存在");
        }
        Map<String, List<AgentQaResult>> byRun = new LinkedHashMap<>();
        runs.forEach(r -> byRun.put(r.getId(), resultRepository.findByRunIdOrderBySeqAsc(r.getId())));
        Map<String, Object> v = AgentQaBaseline.report(runs, byRun);
        v.put("batchId", batchId);
        return v;
    }

    public byte[] baselineCsv(String agentId, String batchId, CurrentActor actor) {
        return AgentQaBaseline.csv(baselineReport(agentId, batchId, actor));
    }

    private AgentQaRun createRun(Agent agent, String mode, String label, List<AgentQaCase> cases, String batchId,
                                 String knowledgeMode, CurrentActor actor) {
        AgentQaRun run = new AgentQaRun();
        run.setAgentId(agent.getId());
        run.setMode(mode);
        run.setBatchId(batchId);
        run.setKnowledgeMode(knowledgeMode);
        run.setLabel(limit(label, 200));
        run.setStatus(AgentQaRun.QUEUED);
        run.setTotal(cases.size());
        run.setCreatedBy(actor == null ? null : actor.getUserId());
        run.setConfigJson(json(configSnapshot(agent, mode)));
        run = runRepository.save(run);
        int seq = 0;
        for (AgentQaCase c : cases) {
            AgentQaResult r = new AgentQaResult();
            r.setRunId(run.getId());
            r.setCaseId(c.getId());
            r.setSeq(seq++);
            r.setStatus(PENDING);
            r.setCaseJson(json(caseView(c)));
            // 题目指定的知识库现在不能用了：不凭快照绕过授权
            String denied = deniedKb(c, actor);
            if (denied != null) {
                r.setStatus(AgentQaResult.ERROR);
                r.setError(denied);
            }
            resultRepository.save(r);
        }
        submit(run.getId());
        return run;
    }

    public Map<String, Object> cancel(String agentId, String runId, CurrentActor actor) {
        manageable(agentId, actor);
        AgentQaRun run = run(agentId, runId);
        if (run.active()) {
            run.setStatus(AgentQaRun.CANCELLED);
            run.setFinishedAt(LocalDateTime.now());
            runRepository.save(run);
        }
        return runView(run, null);
    }

    /** 续跑：异常和没跑到的题重新跑，已经通过 / 答错的保留 */
    public Map<String, Object> resume(String agentId, String runId, CurrentActor actor) {
        manageable(agentId, actor);
        AgentQaRun run = run(agentId, runId);
        if (run.active()) {
            throw new IllegalArgumentException("评测正在进行");
        }
        if (!runRepository.findByAgentIdAndStatusIn(agentId, List.of(AgentQaRun.QUEUED, AgentQaRun.RUNNING)).isEmpty()) {
            throw new IllegalArgumentException("这个智能体有另一次评测正在进行");
        }
        int n = 0;
        for (AgentQaResult r : resultRepository.findByRunIdOrderBySeqAsc(runId)) {
            if (AgentQaResult.ERROR.equals(r.getStatus()) || PENDING.equals(r.getStatus())) {
                r.setStatus(PENDING);
                r.setError(null);
                resultRepository.save(r);
                n++;
            }
        }
        if (n == 0) {
            throw new IllegalArgumentException("没有需要续跑的题");
        }
        run.setStatus(AgentQaRun.QUEUED);
        run.setFinishedAt(null);
        run.setErrorMessage(null);
        runRepository.save(run);
        submit(run.getId());
        return runView(run, null);
    }

    public void deleteRun(String agentId, String runId, CurrentActor actor) {
        manageable(agentId, actor);
        AgentQaRun run = run(agentId, runId);
        if (run.active()) {
            throw new IllegalArgumentException("评测正在进行，先停止再删除");
        }
        resultRepository.deleteByRunId(runId);
        runRepository.delete(run);
    }

    /** 运行记录分页，最新的在前 */
    public com.shimeta.model.PageResult<Map<String, Object>> listRuns(String agentId, int page, int size, CurrentActor actor) {
        viewable(agentId, actor);
        int p = Math.max(1, page);
        int s = Math.max(1, Math.min(50, size));
        org.springframework.data.domain.Page<AgentQaRun> rows = runRepository.findByAgentIdOrderByCreatedAtDesc(agentId,
                org.springframework.data.domain.PageRequest.of(p - 1, s));
        return new com.shimeta.model.PageResult<>(rows.getContent().stream().map(r -> runView(r, null)).toList(),
                (int) rows.getTotalElements(), p, s);
    }

    /** 报告：汇总指标、和基线比较（默认同模式上一次完成的运行）、逐题结果 */
    public Map<String, Object> report(String agentId, String runId, String baselineId, CurrentActor actor) {
        viewable(agentId, actor);
        AgentQaRun run = run(agentId, runId);
        List<AgentQaResult> results = resultRepository.findByRunIdOrderBySeqAsc(runId);
        AgentQaRun baseline = null;
        if (baselineId != null && !baselineId.isBlank()) {
            baseline = run(agentId, baselineId);
        } else {
            for (AgentQaRun r : runRepository.findTop30ByAgentIdOrderByCreatedAtDesc(agentId)) {
                if (!r.getId().equals(runId) && run.getMode().equals(r.getMode()) && AgentQaRun.DONE.equals(r.getStatus())
                        && Objects.equals(r.getKnowledgeMode(), run.getKnowledgeMode())
                        && r.getCreatedAt() != null && run.getCreatedAt() != null && r.getCreatedAt().isBefore(run.getCreatedAt())) {
                    baseline = r;
                    break;
                }
            }
        }
        Map<String, Object> v = runView(run, null);
        v.put("summary", summary(results));
        if (baseline != null) {
            v.put("baseline", compare(run, results, baseline));
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (AgentQaResult r : results) {
            rows.add(resultView(r));
        }
        v.put("results", rows);
        return v;
    }

    public String traceOf(String agentId, String runId, String resultId, CurrentActor actor) {
        viewable(agentId, actor);
        run(agentId, runId);
        return resultRepository.findById(resultId).filter(r -> runId.equals(r.getRunId()))
                .map(AgentQaResult::getTraceJson).orElse(null);
    }

    public byte[] exportCsv(String agentId, String runId, CurrentActor actor) {
        viewable(agentId, actor);
        run(agentId, runId);
        StringBuilder sb = new StringBuilder("\uFEFF序号,结果,问题,分组,保留问法,期望路径,实际路径,命中 FAQ,方式,相似度,耗时(ms),未通过的检查,回答\n");
        for (AgentQaResult r : resultRepository.findByRunIdOrderBySeqAsc(runId)) {
            JsonNode c = readTree(r.getCaseJson());
            List<String> failed = new ArrayList<>();
            for (JsonNode ch : readTree(r.getChecksJson())) {
                if (!ch.path("ok").asBoolean()) {
                    failed.add(ch.path("name").asText() + "：" + ch.path("detail").asText());
                }
            }
            if (r.getError() != null) {
                failed.add(r.getError());
            }
            sb.append(r.getSeq() + 1).append(',').append(csv(STATUS_TEXT.getOrDefault(r.getStatus(), r.getStatus())))
                    .append(',').append(csv(c.path("question").asText()))
                    .append(',').append(csv(c.path("groupName").asText("")))
                    .append(',').append(c.path("holdout").asBoolean() ? "是" : "否")
                    .append(',').append(csv(PATH_TEXT.getOrDefault(c.path("expectPath").asText(), "")))
                    .append(',').append(csv(r.getPath() == null ? "" : r.getPath()))
                    .append(',').append(csv(r.getFaqQuestion() == null ? "" : r.getFaqQuestion()))
                    .append(',').append(csv(r.getFaqMethod() == null ? "" : r.getFaqMethod()))
                    .append(',').append(r.getSimilarity() == null ? "" : String.format(Locale.ROOT, "%.4f", r.getSimilarity()))
                    .append(',').append(r.getLatencyMs() == null ? "" : r.getLatencyMs())
                    .append(',').append(csv(String.join("；", failed)))
                    .append(',').append(csv(r.getReply() == null ? "" : r.getReply()))
                    .append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    static final Map<String, String> STATUS_TEXT = Map.of(AgentQaResult.PASS, "通过", AgentQaResult.FAIL, "未通过",
            AgentQaResult.ERROR, "异常", AgentQaResult.REVIEW, "待复核", PENDING, "未运行");
    static final Map<String, String> PATH_TEXT = Map.of(AgentQaCase.PATH_ANY, "不限", AgentQaCase.PATH_FAQ, "应直答",
            AgentQaCase.PATH_NOT_FAQ, "不应直答", AgentQaCase.PATH_REFUSE, "应拒答");

    /** 服务重启：没跑完的标为中断，可以续跑 */
    @EventListener(ApplicationReadyEvent.class)
    public void markInterrupted() {
        try {
            for (AgentQaRun r : runRepository.findByStatusIn(List.of(AgentQaRun.QUEUED, AgentQaRun.RUNNING))) {
                r.setStatus(AgentQaRun.INTERRUPTED);
                r.setErrorMessage("服务重启，评测中断，可以续跑");
                r.setFinishedAt(LocalDateTime.now());
                runRepository.save(r);
            }
        } catch (RuntimeException e) {
            log.warn("标记中断的评测失败: {}", e.getMessage());
        }
    }

    private void submit(String runId) {
        if (dispatch) {
            executor.submit(() -> run(runId));
        }
    }

    /** 后台逐题运行；每题跑完立即保存，停止后不再往下跑 */
    void run(String runId) {
        AgentQaRun run = runRepository.findById(runId).orElse(null);
        if (run == null || !run.active()) {
            return;
        }
        Agent agent = agentService.getById(run.getAgentId()).orElse(null);
        if (agent == null) {
            finish(run, AgentQaRun.FAILED, "智能体不存在");
            return;
        }
        run.setStatus(AgentQaRun.RUNNING);
        if (run.getStartedAt() == null) {
            run.setStartedAt(LocalDateTime.now());
        }
        runRepository.save(run);
        try {
            for (AgentQaResult r : resultRepository.findByRunIdOrderBySeqAsc(runId)) {
                if (!PENDING.equals(r.getStatus())) {
                    continue;
                }
                AgentQaRun latest = runRepository.findById(runId).orElse(null);
                if (latest == null || !latest.active()) {
                    return;
                }
                evaluate(agent, run.getMode(), r, run.getKnowledgeMode());
                resultRepository.save(r);
                tally(run);
            }
            AgentQaRun latest = runRepository.findById(runId).orElse(run);
            if (!latest.active()) {
                return;
            }
            Map<String, Object> now = configSnapshot(agentService.getById(agent.getId()).orElse(agent), run.getMode());
            run.setDrift(drift(readMap(run.getConfigJson()), now));
            finish(run, AgentQaRun.DONE, null);
        } catch (RuntimeException e) {
            log.warn("问答评测 {} 失败: {}", runId, e.getMessage());
            finish(run, AgentQaRun.FAILED, e.getMessage());
        }
    }

    private void finish(AgentQaRun run, String status, String error) {
        tally(run);
        run.setStatus(status);
        run.setErrorMessage(limit(error, 500));
        run.setFinishedAt(LocalDateTime.now());
        runRepository.save(run);
    }

    private void tally(AgentQaRun run) {
        int done = 0, pass = 0, fail = 0, err = 0, review = 0;
        long pt = 0, ct = 0;
        for (AgentQaResult r : resultRepository.findByRunIdOrderBySeqAsc(run.getId())) {
            if (PENDING.equals(r.getStatus())) {
                continue;
            }
            done++;
            switch (r.getStatus()) {
                case AgentQaResult.PASS -> pass++;
                case AgentQaResult.FAIL -> fail++;
                case AgentQaResult.REVIEW -> review++;
                default -> err++;
            }
            pt += r.getPromptTokens() == null ? 0 : r.getPromptTokens();
            ct += r.getCompletionTokens() == null ? 0 : r.getCompletionTokens();
        }
        run.setDone(done);
        run.setPassed(pass);
        run.setFailed(fail);
        run.setErrors(err);
        run.setReview(review);
        run.setPromptTokens(pt);
        run.setCompletionTokens(ct);
        runRepository.save(run);
    }

    /** 跑一道题并判定 */
    void evaluate(Agent agent, String mode, AgentQaResult r) {
        evaluate(agent, mode, r, null);
    }

    void evaluate(Agent agent, String mode, AgentQaResult r, String knowledgeMode) {
        Map<String, Object> c = readMap(r.getCaseJson());
        String question = String.valueOf(c.getOrDefault("question", ""));
        @SuppressWarnings("unchecked")
        List<String> caseKbs = (List<String>) c.get("knowledgeBaseIds");
        List<String> kbIds = caseKbs != null && !caseKbs.isEmpty() ? caseKbs
                : agent.getKnowledgeBaseIds() == null ? List.of() : agent.getKnowledgeBaseIds();
        long t0 = System.currentTimeMillis();
        try {
            if (AgentQaRun.MODE_MATCH.equals(mode)) {
                FaqDirectSettings.Effective s = FaqDirectSettings.resolve(agent, null);
                FaqDirectAnswerService.Outcome o = faqDirectAnswerService.match(kbIds, question, s.threshold());
                r.setLatencyMs(System.currentTimeMillis() - t0);
                if (o.hit()) {
                    FaqDirectAnswerService.Match m = o.match();
                    r.setPath(PATH_FAQ);
                    r.setFaqId(m.faq().getId());
                    r.setFaqQuestion(m.faq().getQuestion());
                    r.setFaqMethod(m.method());
                    r.setSimilarity(m.similarity());
                    r.setReply(m.faq().getAnswer());
                    r.setImageCount(m.images() == null ? 0 : m.images().size());
                    r.setVideoCount(m.videos() == null ? 0 : m.videos().size());
                } else {
                    r.setPath(s.missFixed() && !o.technical() ? PATH_FAQ_MISS : PATH_MODEL);
                    r.setSimilarity(o.topSimilarity());
                    r.setFaqQuestion(o.topQuestion());
                    r.setError(o.technical() ? limit("没能完整匹配：" + o.reason(), 500) : null);
                    if (PATH_FAQ_MISS.equals(r.getPath())) {
                        r.setReply(s.missReply());
                    }
                }
                Map<String, Object> trace = new LinkedHashMap<>();
                trace.put("reason", o.reason());
                trace.put("diagnostics", o.diagnostics());
                r.setTraceJson(json(trace));
            } else {
                r.setInContext(inContext(strings(c.get("mustContain")), kbIds, question));
                ChatResponse resp = fullChat(agent, question, caseKbs, knowledgeMode);
                r.setModelCalls(resp.getTrace() == null || resp.getTrace().getSteps() == null ? null
                        : (int) resp.getTrace().getSteps().stream().filter(s -> "LLM".equals(s.getStage())).count());
                // 深度检索的模型调用不单独成链路步骤，用它自己记的次数
                var deep = resp.getTrace() == null ? null : com.shimeta.rag.deep.DeepTrace.parse(json(resp.getTrace()));
                if (deep != null) {
                    r.setStopReason(deep.stopReason());
                    r.setModelCalls(deep.modelRequests());
                }
                r.setLatencyMs(resp.getLatencyMs() != null ? resp.getLatencyMs() : System.currentTimeMillis() - t0);
                String src = resp.getSource();
                r.setPath("FAQ".equals(src) ? PATH_FAQ : "FAQ_MISS".equals(src) ? PATH_FAQ_MISS : PATH_MODEL);
                r.setFaqId(resp.getFaqId());
                r.setFaqMethod(resp.getFaqMatch());
                r.setSimilarity(resp.getFaqSimilarity());
                if (resp.getFaqId() != null) {
                    faqRepository.findById(resp.getFaqId()).ifPresent(f -> r.setFaqQuestion(f.getQuestion()));
                }
                r.setReply(limit(resp.getReply(), 4000));
                r.setImageCount(resp.getImages() == null ? 0 : resp.getImages().size());
                r.setVideoCount(resp.getVideos() == null ? 0 : resp.getVideos().size());
                r.setPromptTokens(resp.getPromptTokens() == null ? 0 : resp.getPromptTokens());
                r.setCompletionTokens(resp.getCompletionTokens() == null ? 0 : resp.getCompletionTokens());
                r.setTraceJson(resp.getTrace() == null ? null : json(resp.getTrace()));
            }
        } catch (TimeoutException e) {
            r.setStatus(AgentQaResult.ERROR);
            r.setError("超过 " + CALL_TIMEOUT_SECONDS + " 秒没有回答");
            r.setLatencyMs(System.currentTimeMillis() - t0);
            return;
        } catch (Exception e) {
            Throwable cause = e instanceof java.util.concurrent.ExecutionException && e.getCause() != null ? e.getCause() : e;
            r.setStatus(AgentQaResult.ERROR);
            r.setError(limit(cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage(), 500));
            r.setLatencyMs(System.currentTimeMillis() - t0);
            return;
        }
        List<Check> checks = judge(c, r, mode, agent);
        r.setChecksJson(json(checks));
        if (checks.isEmpty()) {
            r.setStatus(AgentQaResult.REVIEW);
        } else {
            r.setStatus(checks.stream().allMatch(Check::ok) ? AgentQaResult.PASS : AgentQaResult.FAIL);
        }
    }

    /** 必含事实是否都在检索出的资料里（按先检索后回答的检索看）；没有必含事实或检索出错时为空 */
    private Boolean inContext(List<String> must, List<String> kbIds, String question) {
        if (must.isEmpty() || kbIds.isEmpty() || knowledgeBaseService == null) {
            return null;
        }
        try {
            var context = knowledgeBaseService.buildRetrieval(kbIds, question);
            String text = context == null || context.text() == null ? "" : context.text();
            return must.stream().allMatch(f -> containsFact(text, f));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private ChatResponse fullChat(Agent agent, String question, List<String> caseKbs, String knowledgeMode)
            throws Exception {
        ChatRequest req = new ChatRequest();
        req.setKnowledgeModeDraft(knowledgeMode);
        req.setAgentId(agent.getId());
        req.setMessage(question);
        req.setPrompt(agent.getSystemPrompt());
        req.setEnabledTools(toolsSplit(agent.getToolsConfig())[0]);
        req.setAccount("eval:" + agent.getId());
        req.setTraceEnabled(true);
        req.setEvaluation(true);
        if (caseKbs != null && !caseKbs.isEmpty()) {
            req.setKnowledgeBaseOverride(caseKbs);
        }
        Future<ChatResponse> f = callExecutor.submit(() -> aiChatService.chat(req));
        try {
            return f.get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            throw e;
        }
    }

    /** 确定性判定。MATCH 模式没直答时拿不到最终回答，事实和媒体不检查 */
    static List<Check> judge(Map<String, Object> c, AgentQaResult r, String mode, Agent agent) {
        List<Check> out = new ArrayList<>();
        String path = r.getPath();
        boolean direct = PATH_FAQ.equals(path);
        String expect = String.valueOf(c.getOrDefault("expectPath", AgentQaCase.PATH_ANY));
        String reply = r.getReply();
        switch (expect) {
            case AgentQaCase.PATH_FAQ -> out.add(new Check("应直答", direct, direct ? "直答「" + r.getFaqQuestion() + "」" : pathText(r)));
            case AgentQaCase.PATH_NOT_FAQ -> out.add(new Check("不应直答", !direct, direct ? "直答了「" + r.getFaqQuestion() + "」" : pathText(r)));
            case AgentQaCase.PATH_REFUSE -> {
                boolean refused = PATH_FAQ_MISS.equals(path) || (!direct && containsAny(reply, refusalMarkers(agent)));
                if (!direct && reply == null && AgentQaRun.MODE_MATCH.equals(mode)) {
                    // 只测匹配：交给模型的回答拿不到，只能确认没有直答
                    out.add(new Check("应拒答", true, "没有直答（只测匹配，看不到模型的回答）"));
                } else {
                    out.add(new Check("应拒答", refused, refused ? "已拒答" : direct ? "直答了「" + r.getFaqQuestion() + "」" : "回答里没有说明无法确认"));
                }
            }
            default -> {
            }
        }
        Object expectFaq = c.get("expectFaqId");
        if (expectFaq != null && !String.valueOf(expectFaq).isBlank()) {
            boolean ok = direct && String.valueOf(expectFaq).equals(r.getFaqId());
            out.add(new Check("指定 FAQ", ok, ok ? "命中指定的 FAQ" : direct ? "命中了另一条「" + r.getFaqQuestion() + "」" : "没有直答"));
        }
        List<String> forbid = strings(c.get("forbidFaqIds"));
        if (!forbid.isEmpty()) {
            boolean ok = !direct || !forbid.contains(r.getFaqId());
            out.add(new Check("禁止 FAQ", ok, ok ? "没有命中禁止的 FAQ" : "命中了禁止的「" + r.getFaqQuestion() + "」"));
        }
        boolean hasReply = reply != null;
        // 允许拒答的题：明说无法确认时，不因为缺事实、缺条目判错（禁止事实照查）
        boolean excused = Boolean.TRUE.equals(c.get("allowRefusal")) && containsAny(reply, refusalMarkers(agent));
        List<String> expected = strings(c.get("expectedIds"));
        if (hasReply && !expected.isEmpty()) {
            List<String> missing = expected.stream().filter(f -> !containsFact(reply, f)).toList();
            out.add(new Check("期望条目", excused || missing.isEmpty(),
                    missing.isEmpty() ? "都有" : "缺少：" + String.join("、", missing)));
        }
        List<String> must = strings(c.get("mustContain"));
        List<String> mustNot = strings(c.get("mustNotContain"));
        String media = String.valueOf(c.getOrDefault("expectMedia", "ANY"));
        if (hasReply) {
            if (!must.isEmpty()) {
                List<String> missing = must.stream().filter(f -> !containsFact(reply, f)).toList();
                out.add(new Check("必含事实", excused || missing.isEmpty(),
                        missing.isEmpty() ? "都有" : excused ? "已拒答（本题允许）" : "缺少：" + String.join("、", missing)));
            }
            if (!mustNot.isEmpty()) {
                List<String> found = mustNot.stream().filter(f -> containsFact(reply, f)).toList();
                out.add(new Check("禁止事实", found.isEmpty(), found.isEmpty() ? "都没有" : "出现了：" + String.join("、", found)));
            }
            int n = (r.getImageCount() == null ? 0 : r.getImageCount()) + (r.getVideoCount() == null ? 0 : r.getVideoCount());
            if ("YES".equals(media)) {
                out.add(new Check("媒体", n > 0, n > 0 ? "带了 " + n + " 个图片或视频" : "没有图片或视频"));
            } else if ("NO".equals(media)) {
                out.add(new Check("媒体", n == 0, n == 0 ? "没有图片或视频" : "不应带却带了 " + n + " 个"));
            }
        }
        return out;
    }

    private static String pathText(AgentQaResult r) {
        return PATH_FAQ_MISS.equals(r.getPath()) ? "没命中，返回固定回答" : "没命中，交给模型";
    }

    private static List<String> refusalMarkers(Agent agent) {
        List<String> m = new ArrayList<>(REFUSAL_MARKERS);
        String miss = agent == null ? null : agent.resolveFaqMissReply();
        if (miss != null && !miss.isBlank()) {
            m.add(miss.strip());
        }
        return m;
    }

    /** 一项事实里用 | 分隔几种说法，命中任一即可；比较时忽略空白和大小写 */
    static boolean containsFact(String text, String fact) {
        String t = norm(text);
        for (String alt : fact.split("\\|")) {
            String a = norm(alt);
            if (!a.isEmpty() && t.contains(a)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(String text, List<String> markers) {
        if (text == null) {
            return false;
        }
        String t = norm(text);
        return markers.stream().map(AgentQaEvalService::norm).anyMatch(m -> !m.isEmpty() && t.contains(m));
    }

    private static String norm(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    // ==================== 汇总与比较 ====================

    static Map<String, Object> summary(List<AgentQaResult> results) {
        int pass = 0, fail = 0, err = 0, review = 0, pending = 0;
        int directs = 0, wrongDirect = 0, refuseTotal = 0, refuseOk = 0, factTotal = 0, factMiss = 0;
        int holdTotal = 0, holdPass = 0, mainTotal = 0, mainPass = 0;
        List<Long> faqLat = new ArrayList<>();
        List<Long> modelLat = new ArrayList<>();
        long pt = 0, ct = 0;
        for (AgentQaResult r : results) {
            switch (r.getStatus()) {
                case AgentQaResult.PASS -> pass++;
                case AgentQaResult.FAIL -> fail++;
                case AgentQaResult.REVIEW -> review++;
                case PENDING -> pending++;
                default -> err++;
            }
            if (PENDING.equals(r.getStatus()) || AgentQaResult.ERROR.equals(r.getStatus())) {
                continue;
            }
            Map<String, Object> c = readMap(r.getCaseJson());
            boolean holdout = Boolean.TRUE.equals(c.get("holdout"));
            boolean judged = AgentQaResult.PASS.equals(r.getStatus()) || AgentQaResult.FAIL.equals(r.getStatus());
            if (judged) {
                if (holdout) {
                    holdTotal++;
                    holdPass += AgentQaResult.PASS.equals(r.getStatus()) ? 1 : 0;
                } else {
                    mainTotal++;
                    mainPass += AgentQaResult.PASS.equals(r.getStatus()) ? 1 : 0;
                }
            }
            if (PATH_FAQ.equals(r.getPath())) {
                directs++;
                String expect = String.valueOf(c.getOrDefault("expectPath", "ANY"));
                Object ef = c.get("expectFaqId");
                boolean wrong = AgentQaCase.PATH_NOT_FAQ.equals(expect) || AgentQaCase.PATH_REFUSE.equals(expect)
                        || (ef != null && !String.valueOf(ef).isBlank() && !String.valueOf(ef).equals(r.getFaqId()))
                        || strings(c.get("forbidFaqIds")).contains(r.getFaqId());
                wrongDirect += wrong ? 1 : 0;
                if (r.getLatencyMs() != null) {
                    faqLat.add(r.getLatencyMs());
                }
            } else if (r.getLatencyMs() != null) {
                modelLat.add(r.getLatencyMs());
            }
            for (JsonNode ch : readTree(r.getChecksJson())) {
                String name = ch.path("name").asText();
                if ("应拒答".equals(name)) {
                    refuseTotal++;
                    refuseOk += ch.path("ok").asBoolean() ? 1 : 0;
                } else if ("必含事实".equals(name)) {
                    factTotal++;
                    factMiss += ch.path("ok").asBoolean() ? 0 : 1;
                }
            }
            pt += r.getPromptTokens() == null ? 0 : r.getPromptTokens();
            ct += r.getCompletionTokens() == null ? 0 : r.getCompletionTokens();
        }
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("pass", pass);
        v.put("fail", fail);
        v.put("error", err);
        v.put("review", review);
        v.put("pending", pending);
        v.put("passRate", rate(pass, pass + fail));
        v.put("mainPassRate", rate(mainPass, mainTotal));
        v.put("mainTotal", mainTotal);
        v.put("holdoutPassRate", rate(holdPass, holdTotal));
        v.put("holdoutTotal", holdTotal);
        v.put("directs", directs);
        v.put("wrongDirect", wrongDirect);
        v.put("wrongDirectRate", rate(wrongDirect, directs));
        v.put("refuseTotal", refuseTotal);
        v.put("refuseRate", rate(refuseOk, refuseTotal));
        v.put("factTotal", factTotal);
        v.put("factMiss", factMiss);
        v.put("faqLatency", percentiles(faqLat));
        v.put("modelLatency", percentiles(modelLat));
        v.put("promptTokens", pt);
        v.put("completionTokens", ct);
        return v;
    }

    private Map<String, Object> compare(AgentQaRun run, List<AgentQaResult> results, AgentQaRun baseline) {
        Map<String, String> before = new HashMap<>();
        for (AgentQaResult r : resultRepository.findByRunIdOrderBySeqAsc(baseline.getId())) {
            before.put(r.getCaseId(), r.getStatus());
        }
        List<String> newFailures = new ArrayList<>();
        List<String> fixed = new ArrayList<>();
        for (AgentQaResult r : results) {
            String b = before.get(r.getCaseId());
            if (b == null) {
                continue;
            }
            boolean nowBad = AgentQaResult.FAIL.equals(r.getStatus()) || AgentQaResult.ERROR.equals(r.getStatus());
            if (AgentQaResult.PASS.equals(b) && nowBad) {
                newFailures.add(r.getId());
            } else if (AgentQaResult.FAIL.equals(b) && AgentQaResult.PASS.equals(r.getStatus())) {
                fixed.add(r.getId());
            }
        }
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("runId", baseline.getId());
        v.put("label", baseline.getLabel());
        v.put("createdAt", baseline.getCreatedAt());
        v.put("passed", baseline.getPassed());
        v.put("failed", baseline.getFailed());
        v.put("newFailures", newFailures);
        v.put("fixed", fixed);
        v.put("configChanges", configChanges(readMap(baseline.getConfigJson()), readMap(run.getConfigJson())));
        v.put("comparable", baseline.getDrift() == null && run.getDrift() == null);
        return v;
    }

    static List<String> configChanges(Map<String, Object> a, Map<String, Object> b) {
        Map<String, String> names = new LinkedHashMap<>();
        names.put("faqDirectEnabled", "FAQ 直答开关");
        names.put("threshold", "直答门槛");
        names.put("missMode", "没命中时");
        names.put("knowledgeBaseIds", "知识库");
        names.put("promptHash", "提示词");
        names.put("model", "模型");
        names.put("primaryProviderId", "主通道");
        names.put("temperature", "温度");
        names.put("knowledgeMode", "知识库调用方式");
        names.put("tools", "工具");
        names.put("knowledge", "FAQ 内容");
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, String> e : names.entrySet()) {
            if (!Objects.equals(String.valueOf(a.get(e.getKey())), String.valueOf(b.get(e.getKey())))) {
                out.add(e.getValue());
            }
        }
        return out;
    }

    static String drift(Map<String, Object> start, Map<String, Object> end) {
        List<String> changes = configChanges(start, end);
        return changes.isEmpty() ? null : limit("运行期间变了：" + String.join("、", changes), 300);
    }

    /** 配置快照：直答设置、知识库、提示词摘要、模型、工具，以及 FAQ 内容指纹（条数、问法数、最后修改时间） */
    Map<String, Object> configSnapshot(Agent agent, String mode) {
        FaqDirectSettings.Effective s = FaqDirectSettings.resolve(agent, null);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("mode", mode);
        v.put("faqDirectEnabled", s.enabled());
        v.put("threshold", s.threshold());
        v.put("missMode", s.missFixed() ? "固定回答" : "交给模型");
        List<String> kbIds = agent.getKnowledgeBaseIds() == null ? List.of() : agent.getKnowledgeBaseIds();
        v.put("knowledgeBaseIds", kbIds);
        List<String> kbNames = new ArrayList<>();
        int faqCount = 0;
        int aliasCount = 0;
        LocalDateTime last = null;
        for (String id : kbIds) {
            Optional<KnowledgeBase> kb = knowledgeBaseRepository.findById(id);
            kb.ifPresent(k -> kbNames.add(k.getName()));
            if (kb.isEmpty() || "DIFY".equalsIgnoreCase(kb.get().getProvider())) {
                continue;
            }
            for (KnowledgeFaq f : faqRepository.findEnabledByKnowledgeBaseIds(List.of(id))) {
                faqCount++;
                if (f.getUpdatedAt() != null && (last == null || f.getUpdatedAt().isAfter(last))) {
                    last = f.getUpdatedAt();
                }
            }
            for (List<String> a : faqAliasService.activeAliasesOf(id).values()) {
                aliasCount += a.size();
            }
        }
        v.put("knowledgeBaseNames", kbNames);
        v.put("knowledge", faqCount + " 条 FAQ / " + aliasCount + " 个相似问法 / " + (last == null ? "-" : last.withNano(0)));
        String prompt = agent.getSystemPrompt() == null ? "" : agent.getSystemPrompt();
        v.put("promptHash", sha(prompt));
        v.put("promptLength", prompt.length());
        v.put("model", agent.getModelName());
        v.put("primaryProviderId", agent.getPrimaryProviderId());
        v.put("temperature", agent.getTemperature());
        v.put("knowledgeMode", agent.getKnowledgeMode());
        List<String>[] tools = toolsSplit(agent.getToolsConfig());
        v.put("tools", tools[0]);
        v.put("skippedTools", tools[1]);
        return v;
    }

    /** [评测时用的工具, 评测时跳过的工具]：只保留时间、联网搜索这类没有副作用的内置工具，MCP 和自定义 HTTP 工具都不调用 */
    @SuppressWarnings("unchecked")
    static List<String>[] toolsSplit(String toolsConfig) {
        List<String> keep = new ArrayList<>();
        List<String> skip = new ArrayList<>();
        if (toolsConfig == null || toolsConfig.isBlank()) {
            return new List[]{null, skip};
        }
        try {
            JsonNode root = JSON.readTree(toolsConfig);
            if (!root.isArray()) {
                return new List[]{null, skip};
            }
            for (JsonNode item : root) {
                if (!item.path("enabled").asBoolean(true)) {
                    continue;
                }
                String name = item.path("name").asText();
                if (name.isBlank()) {
                    continue;
                }
                if (safeTool(name)) {
                    keep.add(name);
                } else {
                    skip.add(name);
                }
            }
        } catch (Exception e) {
            return new List[]{null, skip};
        }
        return new List[]{keep, skip};
    }

    static boolean safeTool(String name) {
        return name.startsWith("time_") || name.equals("get_current_time") || name.equals("calculate_weekday")
                || name.equals("convert_timezone") || name.equals("timestamp_converter") || name.equals("date_calculator")
                || name.contains("web_search");
    }

    // ==================== 视图 ====================

    static Map<String, Object> caseView(AgentQaCase c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.getId());
        m.put("question", c.getQuestion());
        m.put("groupName", c.getGroupName());
        m.put("holdout", Boolean.TRUE.equals(c.getHoldout()));
        m.put("knowledgeBaseIds", strings(parse(c.getKnowledgeBaseIds())));
        m.put("expectPath", c.getExpectPath());
        m.put("expectFaqId", c.getExpectFaqId());
        m.put("forbidFaqIds", strings(parse(c.getForbidFaqIds())));
        m.put("mustContain", strings(parse(c.getMustContain())));
        m.put("mustNotContain", strings(parse(c.getMustNotContain())));
        m.put("expectMedia", c.getExpectMedia());
        m.put("category", c.getCategory());
        m.put("expectedIds", strings(parse(c.getExpectedIds())));
        m.put("allowRefusal", Boolean.TRUE.equals(c.getAllowRefusal()));
        m.put("note", c.getNote());
        m.put("source", c.getSource());
        m.put("enabled", !Boolean.FALSE.equals(c.getEnabled()));
        m.put("updatedAt", c.getUpdatedAt() != null ? c.getUpdatedAt() : c.getCreatedAt());
        return m;
    }

    private static Map<String, Object> runView(AgentQaRun r, Object extra) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("mode", r.getMode());
        m.put("batchId", r.getBatchId());
        m.put("knowledgeMode", r.getKnowledgeMode());
        m.put("status", r.getStatus());
        m.put("label", r.getLabel());
        m.put("total", r.getTotal());
        m.put("done", r.getDone());
        m.put("passed", r.getPassed());
        m.put("failed", r.getFailed());
        m.put("errors", r.getErrors());
        m.put("review", r.getReview());
        m.put("drift", r.getDrift());
        m.put("promptTokens", r.getPromptTokens());
        m.put("completionTokens", r.getCompletionTokens());
        m.put("errorMessage", r.getErrorMessage());
        m.put("config", readMap(r.getConfigJson()));
        m.put("createdAt", r.getCreatedAt());
        m.put("startedAt", r.getStartedAt());
        m.put("finishedAt", r.getFinishedAt());
        return m;
    }

    private static Map<String, Object> resultView(AgentQaResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("caseId", r.getCaseId());
        m.put("seq", r.getSeq());
        m.put("status", r.getStatus());
        m.put("case", readMap(r.getCaseJson()));
        m.put("path", r.getPath());
        m.put("faqId", r.getFaqId());
        m.put("faqQuestion", r.getFaqQuestion());
        m.put("faqMethod", r.getFaqMethod());
        m.put("similarity", r.getSimilarity());
        m.put("reply", r.getReply());
        m.put("imageCount", r.getImageCount());
        m.put("videoCount", r.getVideoCount());
        m.put("latencyMs", r.getLatencyMs());
        m.put("tokens", (r.getPromptTokens() == null ? 0 : r.getPromptTokens()) + (r.getCompletionTokens() == null ? 0 : r.getCompletionTokens()));
        m.put("checks", readList(r.getChecksJson()));
        m.put("error", r.getError());
        m.put("hasTrace", r.getTraceJson() != null);
        return m;
    }

    // ==================== 内部 ====================

    private void apply(AgentQaCase c, CaseRequest req, Agent agent, CurrentActor actor) {
        if (req == null) {
            throw new IllegalArgumentException("请填写题目");
        }
        String q = trim(req.question());
        if (q == null) {
            throw new IllegalArgumentException("问题不能为空");
        }
        if (q.length() > 500) {
            throw new IllegalArgumentException("问题最多 500 字");
        }
        String path = req.expectPath() == null ? AgentQaCase.PATH_ANY : req.expectPath().trim().toUpperCase(Locale.ROOT);
        if (!PATHS.contains(path)) {
            throw new IllegalArgumentException("期望路径不对：" + req.expectPath());
        }
        String media = req.expectMedia() == null ? "ANY" : req.expectMedia().trim().toUpperCase(Locale.ROOT);
        if (!MEDIA.contains(media)) {
            throw new IllegalArgumentException("期望媒体不对：" + req.expectMedia());
        }
        List<String> kbIds = clean(req.knowledgeBaseIds());
        for (String id : kbIds) {
            KnowledgeBase kb = knowledgeBaseRepository.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + id));
            if (actor == null || !authorizationService.canViewKnowledgeBase(actor, kb)) {
                throw new IllegalArgumentException("没有知识库「" + kb.getName() + "」的使用权限");
            }
        }
        String expectFaq = trim(req.expectFaqId());
        List<String> forbid = clean(req.forbidFaqIds());
        if (expectFaq != null && forbid.contains(expectFaq)) {
            throw new IllegalArgumentException("同一条 FAQ 不能既是期望又是禁止");
        }
        if (expectFaq != null && (AgentQaCase.PATH_NOT_FAQ.equals(path) || AgentQaCase.PATH_REFUSE.equals(path))) {
            throw new IllegalArgumentException("期望「不应直答 / 应拒答」时不能再指定期望 FAQ");
        }
        List<String> must = clean(req.mustContain());
        List<String> mustNot = clean(req.mustNotContain());
        for (String f : must) {
            if (mustNot.contains(f)) {
                throw new IllegalArgumentException("「" + f + "」不能既是必含又是禁止");
            }
        }
        c.setQuestion(q);
        c.setGroupName(limit(trim(req.groupName()), 200));
        c.setHoldout(Boolean.TRUE.equals(req.holdout()));
        c.setKnowledgeBaseIds(kbIds.isEmpty() ? null : json(kbIds));
        c.setExpectPath(path);
        c.setExpectFaqId(expectFaq);
        c.setForbidFaqIds(forbid.isEmpty() ? null : json(forbid));
        c.setMustContain(must.isEmpty() ? null : json(must));
        c.setMustNotContain(mustNot.isEmpty() ? null : json(mustNot));
        c.setExpectMedia(media);
        String category = trim(req.category());
        if (category != null && !CATEGORIES.contains(category.toUpperCase(Locale.ROOT))) {
            throw new IllegalArgumentException("类别只能是 " + String.join(" / ", CATEGORIES));
        }
        c.setCategory(category == null ? null : category.toUpperCase(Locale.ROOT));
        List<String> expected = req.expectedIds() == null ? List.of()
                : req.expectedIds().stream().filter(x -> x != null && !x.isBlank()).map(String::strip).distinct()
                .limit(100).toList();
        c.setExpectedIds(expected.isEmpty() ? null : json(expected));
        c.setAllowRefusal(Boolean.TRUE.equals(req.allowRefusal()));
        c.setNote(limit(trim(req.note()), 500));
        c.setEnabled(!Boolean.FALSE.equals(req.enabled()));
        c.setUpdatedAt(LocalDateTime.now());
    }

    private String deniedKb(AgentQaCase c, CurrentActor actor) {
        for (String id : strings(parse(c.getKnowledgeBaseIds()))) {
            KnowledgeBase kb = knowledgeBaseRepository.findById(id).orElse(null);
            if (kb == null) {
                return "题目指定的知识库已删除";
            }
            if (actor == null || !authorizationService.canViewKnowledgeBase(actor, kb)) {
                return "没有题目指定的知识库「" + kb.getName() + "」的使用权限";
            }
        }
        return null;
    }

    private Set<String> existingKeys(String agentId) {
        Set<String> s = new HashSet<>();
        for (AgentQaCase c : caseRepository.findByAgentIdOrderByCreatedAtAsc(agentId)) {
            s.add(FaqDirectAnswerService.strictKey(c.getQuestion()));
        }
        return s;
    }

    private AgentQaRun run(String agentId, String runId) {
        return runRepository.findById(runId).filter(r -> agentId.equals(r.getAgentId()))
                .orElseThrow(() -> new IllegalArgumentException("评测记录不存在"));
    }

    private Agent viewable(String agentId, CurrentActor actor) {
        Agent agent = agentService.getById(agentId).orElseThrow(() -> new IllegalArgumentException("智能体不存在"));
        if (actor == null || !authorizationService.canViewAgent(actor, agent)) {
            throw new IllegalStateException("权限不足：无法查看该智能体");
        }
        return agent;
    }

    private Agent manageable(String agentId, CurrentActor actor) {
        Agent agent = agentService.getById(agentId).orElseThrow(() -> new IllegalArgumentException("智能体不存在"));
        if (actor == null || !authorizationService.canManageAgent(actor, agent)) {
            throw new IllegalStateException("权限不足：无法修改该智能体的评测");
        }
        return agent;
    }

    private KnowledgeBase viewableKb(String kbId, CurrentActor actor) {
        KnowledgeBase kb = knowledgeBaseRepository.findById(kbId).orElseThrow(() -> new IllegalArgumentException("知识库不存在"));
        if (actor == null || !authorizationService.canViewKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权查看该知识库");
        }
        return kb;
    }

    private static String mode(String mode) {
        String m = mode == null ? AgentQaRun.MODE_MATCH : mode.trim().toUpperCase(Locale.ROOT);
        if (!AgentQaRun.MODE_MATCH.equals(m) && !AgentQaRun.MODE_FULL.equals(m)) {
            throw new IllegalArgumentException("评测模式只能是只测匹配或完整问答");
        }
        return m;
    }

    static String pathOf(String text) {
        if (text == null) {
            return AgentQaCase.PATH_ANY;
        }
        return switch (text.strip()) {
            case "应直答", "直答", "FAQ" -> AgentQaCase.PATH_FAQ;
            case "不应直答", "不直答", "NOT_FAQ" -> AgentQaCase.PATH_NOT_FAQ;
            case "应拒答", "拒答", "REFUSE" -> AgentQaCase.PATH_REFUSE;
            case "不限", "", "ANY" -> AgentQaCase.PATH_ANY;
            default -> throw new IllegalArgumentException("期望路径只能填 不限 / 应直答 / 不应直答 / 应拒答");
        };
    }

    static String mediaOf(String text) {
        if (text == null) {
            return "ANY";
        }
        return switch (text.strip()) {
            case "有", "YES" -> "YES";
            case "无", "没有", "NO" -> "NO";
            case "不限", "", "ANY" -> "ANY";
            default -> throw new IllegalArgumentException("期望媒体只能填 不限 / 有 / 无");
        };
    }

    static List<String> split(String text) {
        if (text == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String p : text.split("[\\r\\n;；]+")) {
            if (!p.isBlank()) {
                out.add(p.strip());
            }
        }
        return out;
    }

    private static String cell(Row row, Map<String, Integer> col, String name, DataFormatter fmt) {
        Integer i = col.get(name);
        if (row == null || i == null) {
            return null;
        }
        Cell c = row.getCell(i);
        String v = c == null ? null : fmt.formatCellValue(c);
        return v == null || v.isBlank() ? null : v.strip();
    }

    private static List<String> clean(List<String> in) {
        if (in == null) {
            return List.of();
        }
        LinkedHashSet<String> s = new LinkedHashSet<>();
        for (String v : in) {
            if (v != null && !v.isBlank()) {
                s.add(limit(v.strip(), 200));
            }
        }
        return new ArrayList<>(s).subList(0, Math.min(s.size(), 20));
    }

    @SuppressWarnings("unchecked")
    private static List<String> strings(Object v) {
        if (v instanceof List<?> l) {
            List<String> out = new ArrayList<>();
            for (Object o : l) {
                if (o != null) {
                    out.add(String.valueOf(o));
                }
            }
            return out;
        }
        return List.of();
    }

    private static Object parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(json, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    static Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return JSON.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static List<Object> readList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return JSON.readValue(json, new TypeReference<List<Object>>() {
            });
        } catch (Exception e) {
            return List.of();
        }
    }

    private static JsonNode readTree(String json) {
        try {
            return json == null ? JSON.createArrayNode() : JSON.readTree(json);
        } catch (Exception e) {
            return JSON.createArrayNode();
        }
    }

    private static Double rate(int a, int b) {
        return b == 0 ? null : Math.round(a * 10000.0 / b) / 10000.0;
    }

    private static Map<String, Object> percentiles(List<Long> values) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", values.size());
        if (values.isEmpty()) {
            return m;
        }
        List<Long> s = new ArrayList<>(values);
        s.sort(Long::compare);
        m.put("p50", s.get((int) Math.floor((s.size() - 1) * 0.5)));
        m.put("p95", s.get((int) Math.floor((s.size() - 1) * 0.95)));
        return m;
    }

    private static String sha(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(s.hashCode());
        }
    }

    private static String csv(String v) {
        String t = v == null ? "" : v.replace("\r", " ").replace("\n", " ");
        if (!t.isEmpty() && "=+-@".indexOf(t.charAt(0)) >= 0) {
            t = "'" + t;
        }
        return "\"" + t.replace("\"", "\"\"") + "\"";
    }

    private static String json(Object v) {
        try {
            return JSON.writeValueAsString(v);
        } catch (Exception e) {
            return null;
        }
    }

    private static String trim(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }

    private static String limit(String v, int max) {
        return v == null || v.length() <= max ? v : v.substring(0, max);
    }
}
