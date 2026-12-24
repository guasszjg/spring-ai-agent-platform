package com.shimeta.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.ChatGeneration;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeQaCandidate;
import com.shimeta.model.KnowledgeQaJob;
import com.shimeta.model.PageResult;
import com.shimeta.rag.dto.CreateFaqRequest;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.repository.KnowledgeQaCandidateRepository;
import com.shimeta.repository.KnowledgeQaJobRepository;
import com.shimeta.security.CurrentActor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 从文档提取问答对：按父块（普通分块时把相邻小块拼到约 1500 字）逐段调用大模型，
 * 抽出的问答进「待审核」，人工通过后写入 FAQ（同问题按 SKIP / OVERWRITE 处理）。
 * 任务在后台单线程依次执行；服务重启时未完成的任务标为失败，可重新提取
 */
@Service
public class QaExtractionService {

    private static final Logger log = LoggerFactory.getLogger(QaExtractionService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    static final int UNIT_TARGET_CHARS = 1500;
    static final int MAX_QUESTION_CHARS = 200;
    static final int MAX_ANSWER_CHARS = 2000;
    static final int DEFAULT_MAX_PER_UNIT = 5;
    static final int CALL_TIMEOUT_MS = 120_000;
    static final String DEFAULT_CATEGORY = "文档提取";
    static final String PROMPT_VERSION = "qa-v1";

    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeDocumentChunkRepository chunkRepository;
    private final KnowledgeFaqRepository faqRepository;
    private final KnowledgeQaJobRepository jobRepository;
    private final KnowledgeQaCandidateRepository candidateRepository;
    private final ResourceAuthorizationService authorizationService;
    private final LlmGatewayService gatewayService;
    private final FaqImportService faqImportService;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "kb-qa-extract");
        t.setDaemon(true);
        return t;
    });
    /** 测试时关掉自动派发，由测试直接调用 run */
    volatile boolean dispatch = true;

    public QaExtractionService(KnowledgeBaseRepository knowledgeBaseRepository,
                               KnowledgeDocumentRepository documentRepository,
                               KnowledgeDocumentChunkRepository chunkRepository,
                               KnowledgeFaqRepository faqRepository,
                               KnowledgeQaJobRepository jobRepository,
                               KnowledgeQaCandidateRepository candidateRepository,
                               ResourceAuthorizationService authorizationService,
                               LlmGatewayService gatewayService,
                               FaqImportService faqImportService) {
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.documentRepository = documentRepository;
        this.chunkRepository = chunkRepository;
        this.faqRepository = faqRepository;
        this.jobRepository = jobRepository;
        this.candidateRepository = candidateRepository;
        this.authorizationService = authorizationService;
        this.gatewayService = gatewayService;
        this.faqImportService = faqImportService;
    }

    /** 提取请求：通道和模型为空时用 AI 助手通道（再否则平台默认通道） */
    public record StartRequest(String providerId, String model, Integer maxPerUnit) {
    }

    /** 一段送给模型的原文 */
    record Unit(String title, String text) {
    }

    /** 模型返回的一条问答 */
    record ExtractedQa(String question, String answer) {
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void failInterruptedJobs() {
        try {
            int n = jobRepository.failActive("服务重启，任务中断。已提取的问答保留在待审核列表，可重新提取", LocalDateTime.now());
            if (n > 0) {
                log.info("问答对提取：{} 个未完成的任务已标为中断", n);
            }
        } catch (Exception e) {
            log.warn("问答对提取任务状态恢复失败: {}", e.getMessage());
        }
    }

    // ==================== 任务 ====================

    @Transactional(readOnly = true)
    public Map<String, Object> estimate(String kbId, String docId, CurrentActor actor) {
        KnowledgeBase kb = manageable(kbId, actor);
        KnowledgeDocument doc = document(kb, docId);
        List<Unit> units = units(doc);
        long chars = units.stream().mapToLong(u -> u.text().length()).sum();
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("units", units.size());
        v.put("chars", chars);
        // 中文约 1 字 1 token；每段另加提示词约 350 token，输出按每段约 500 token 估算
        v.put("estimatedPromptTokens", chars + units.size() * 350L);
        v.put("estimatedCompletionTokens", units.size() * 500L);
        v.put("running", !jobRepository.findByDocumentIdAndStatusIn(doc.getId(),
                List.of(KnowledgeQaJob.QUEUED, KnowledgeQaJob.RUNNING)).isEmpty());
        return v;
    }

    @Transactional
    public KnowledgeQaJob start(String kbId, String docId, StartRequest req, CurrentActor actor) {
        KnowledgeBase kb = manageable(kbId, actor);
        if (!"SPRING_AI".equalsIgnoreCase(kb.getProvider())) {
            throw new IllegalArgumentException("Dify 知识库的文档由 Dify 管理，不支持提取问答对");
        }
        KnowledgeDocument doc = document(kb, docId);
        if (!jobRepository.findByDocumentIdAndStatusIn(doc.getId(), List.of(KnowledgeQaJob.QUEUED, KnowledgeQaJob.RUNNING)).isEmpty()) {
            throw new IllegalArgumentException("这个文档正在提取问答对，请等它完成");
        }
        if (units(doc).isEmpty()) {
            throw new IllegalArgumentException("这个文档没有可用的分块，无法提取");
        }
        int maxPerUnit = req == null || req.maxPerUnit() == null ? DEFAULT_MAX_PER_UNIT : req.maxPerUnit();
        if (maxPerUnit < 1 || maxPerUnit > 10) {
            throw new IllegalArgumentException("每段最多提取条数需在 1～10 之间");
        }
        LlmGatewayService.BackgroundRoute route = gatewayService.resolveBackgroundRoute(
                req == null ? null : req.providerId(), req == null ? null : req.model());
        KnowledgeQaJob job = new KnowledgeQaJob();
        job.setKnowledgeBaseId(kb.getId());
        job.setDocumentId(doc.getId());
        job.setDocumentName(doc.getName());
        job.setStatus(KnowledgeQaJob.QUEUED);
        job.setProviderId(route.provider().getId());
        job.setProviderName(route.provider().getName());
        job.setModel(route.model());
        if (route.notice() != null) {
            // 设置的后台生成默认通道不可用、改用了别的通道：写进任务记录
            job.setErrorMessage("说明：" + route.notice());
        }
        job.setMaxPerUnit(maxPerUnit);
        job.setCreatedBy(actor.getUserId());
        job = jobRepository.save(job);
        String jobId = job.getId();
        org.springframework.transaction.support.TransactionSynchronization sync =
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        executor.submit(() -> run(jobId));
                    }
                };
        if (!dispatch) {
            return job;
        }
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(sync);
        } else {
            executor.submit(() -> run(jobId));
        }
        return job;
    }

    void run(String jobId) {
        KnowledgeQaJob job = jobRepository.findById(jobId).orElse(null);
        if (job == null || !KnowledgeQaJob.QUEUED.equals(job.getStatus())) {
            return;
        }
        KnowledgeDocument doc = documentRepository.findById(job.getDocumentId()).orElse(null);
        if (doc == null) {
            finish(job, KnowledgeQaJob.FAILED, "文档已被删除");
            return;
        }
        List<Unit> units = units(doc);
        job.setStatus(KnowledgeQaJob.RUNNING);
        job.setStartedAt(LocalDateTime.now());
        job.setTotalUnits(units.size());
        job = jobRepository.save(job);

        LlmGatewayService.BackgroundRoute route;
        try {
            route = gatewayService.resolveBackgroundRoute(job.getProviderId(), job.getModel());
        } catch (Exception e) {
            finish(job, KnowledgeQaJob.FAILED, "模型通道不可用：" + e.getMessage());
            return;
        }
        Map<String, String> existingFaq = existingFaqKeys(job.getKnowledgeBaseId());
        // 重新提取时，这个文档提取过的问题不再加入：待审核、已通过的不重复，已丢弃的不再出现
        Set<String> seen = new HashSet<>();
        for (String q : candidateRepository.findExtractedQuestionsByDocumentId(job.getDocumentId())) {
            String key = FaqImportService.questionKey(q);
            if (!key.isEmpty()) {
                seen.add(key);
            }
        }
        String lastError = null;
        for (Unit unit : units) {
            KnowledgeQaJob fresh = jobRepository.findById(jobId).orElse(null);
            if (fresh == null || KnowledgeQaJob.CANCELLED.equals(fresh.getStatus())) {
                return;
            }
            job = fresh;
            try {
                LlmGatewayService.Completion c = gatewayService.completeOnce(route, messages(unit, job.getMaxPerUnit()),
                        generation(), CALL_TIMEOUT_MS);
                job.setPromptTokens(job.getPromptTokens() + Math.max(0, c.promptTokens()));
                job.setCompletionTokens(job.getCompletionTokens() + Math.max(0, c.completionTokens()));
                List<ExtractedQa> items = parse(c.content(), job.getMaxPerUnit());
                for (ExtractedQa qa : items) {
                    String key = FaqImportService.questionKey(qa.question());
                    if (key.isEmpty() || !seen.add(key)) {
                        continue;
                    }
                    KnowledgeQaCandidate cand = new KnowledgeQaCandidate();
                    cand.setKnowledgeBaseId(job.getKnowledgeBaseId());
                    cand.setDocumentId(job.getDocumentId());
                    cand.setJobId(jobId);
                    cand.setQuestion(qa.question());
                    cand.setAnswer(qa.answer());
                    cand.setSourceTitle(limit(unit.title(), 500));
                    cand.setSourceExcerpt(unit.text());
                    cand.setDuplicateFaqId(existingFaq.get(key));
                    candidateRepository.save(cand);
                    job.setExtracted(job.getExtracted() + 1);
                }
            } catch (Exception e) {
                job.setFailedUnits(job.getFailedUnits() + 1);
                lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                log.warn("问答对提取失败 job={} : {}", jobId, lastError);
            }
            job.setDoneUnits(job.getDoneUnits() + 1);
            job = jobRepository.save(job);
        }
        boolean allFailed = job.getTotalUnits() > 0 && job.getFailedUnits().equals(job.getTotalUnits());
        finish(job, allFailed ? KnowledgeQaJob.FAILED : KnowledgeQaJob.DONE,
                job.getFailedUnits() > 0 ? job.getFailedUnits() + " 段调用失败：" + limit(lastError, 300) : null);
    }

    private void finish(KnowledgeQaJob job, String status, String error) {
        job.setStatus(status);
        // 没有错误时保留开始时写的通道说明
        job.setErrorMessage(error != null || job.getErrorMessage() == null || !job.getErrorMessage().startsWith("说明：")
                ? error : job.getErrorMessage());
        job.setFinishedAt(LocalDateTime.now());
        jobRepository.save(job);
    }

    @Transactional
    public KnowledgeQaJob cancel(String kbId, String jobId, CurrentActor actor) {
        manageable(kbId, actor);
        KnowledgeQaJob job = jobRepository.findById(jobId).filter(j -> kbId.equals(j.getKnowledgeBaseId()))
                .orElseThrow(() -> new IllegalArgumentException("任务不存在"));
        if (!job.active()) {
            throw new IllegalArgumentException("任务已结束");
        }
        job.setStatus(KnowledgeQaJob.CANCELLED);
        job.setFinishedAt(LocalDateTime.now());
        job.setErrorMessage("已手动停止，已提取的问答保留在待审核列表");
        return jobRepository.save(job);
    }

    @Transactional(readOnly = true)
    public List<KnowledgeQaJob> jobs(String kbId, String docId, CurrentActor actor) {
        viewable(kbId, actor);
        return jobRepository.findTop20ByKnowledgeBaseIdOrderByCreatedAtDesc(kbId).stream()
                .filter(j -> docId == null || docId.isBlank() || docId.equals(j.getDocumentId()))
                .toList();
    }

    // ==================== 审核 ====================

    @Transactional(readOnly = true)
    public PageResult<Map<String, Object>> candidates(String kbId, String status, String docId, String keyword,
                                                      int page, int size, CurrentActor actor) {
        viewable(kbId, actor);
        String st = status == null || status.isBlank() || "ALL".equalsIgnoreCase(status) ? null : status.trim().toUpperCase();
        // 参数不传 null：PostgreSQL 推断不出 null 参数的类型，查询会直接报错
        var p = candidateRepository.search(kbId, st == null ? "" : st, docId == null || docId.isBlank() ? "" : docId,
                keyword == null || keyword.isBlank() ? "" : keyword.trim().toLowerCase(java.util.Locale.ROOT),
                PageRequest.of(Math.max(0, page - 1), Math.max(1, Math.min(100, size)), Sort.by(Sort.Direction.ASC, "createdAt")));
        Map<String, String> docNames = new HashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (KnowledgeQaCandidate c : p.getContent()) {
            String name = docNames.computeIfAbsent(c.getDocumentId(),
                    id -> documentRepository.findById(id).map(KnowledgeDocument::getName).orElse("（文档已删除）"));
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("id", c.getId());
            v.put("question", c.getQuestion());
            v.put("answer", c.getAnswer());
            v.put("imageUrls", images(c));
            v.put("status", c.getStatus());
            v.put("documentId", c.getDocumentId());
            v.put("documentName", name);
            v.put("sourceTitle", c.getSourceTitle());
            v.put("sourceExcerpt", c.getSourceExcerpt());
            v.put("duplicateFaqId", c.getDuplicateFaqId());
            v.put("faqId", c.getFaqId());
            v.put("createdAt", c.getCreatedAt());
            v.put("reviewedAt", c.getReviewedAt());
            rows.add(v);
        }
        return new PageResult<>(rows, p.getTotalElements(), Math.max(1, page), Math.max(1, Math.min(100, size)));
    }

    static final int MAX_BULK_IDS = 5000;

    /** 「全部通过 / 全部丢弃」用：符合筛选条件的全部待审核问答 ID（最多 5000 条），前端分批提交以显示进度 */
    @Transactional(readOnly = true)
    public List<String> pendingIds(String kbId, String docId, String keyword, CurrentActor actor) {
        manageable(kbId, actor);
        return candidateRepository.findPendingIds(kbId, docId == null || docId.isBlank() ? "" : docId,
                keyword == null || keyword.isBlank() ? "" : keyword.trim().toLowerCase(java.util.Locale.ROOT),
                PageRequest.of(0, MAX_BULK_IDS));
    }

    @Transactional(readOnly = true)
    public long pendingCount(String kbId, CurrentActor actor) {
        viewable(kbId, actor);
        return candidateRepository.countByKnowledgeBaseIdAndStatus(kbId, KnowledgeQaCandidate.PENDING);
    }

    @Transactional
    public KnowledgeQaCandidate update(String kbId, String id, String question, String answer, CurrentActor actor) {
        return update(kbId, id, question, answer, null, actor);
    }

    /** @param imageUrls 配图地址，null 表示不改，空列表表示清空 */
    @Transactional
    public KnowledgeQaCandidate update(String kbId, String id, String question, String answer, List<String> imageUrls,
                                       CurrentActor actor) {
        manageable(kbId, actor);
        KnowledgeQaCandidate c = candidateRepository.findById(id).filter(x -> kbId.equals(x.getKnowledgeBaseId()))
                .orElseThrow(() -> new IllegalArgumentException("问答不存在"));
        if (!KnowledgeQaCandidate.PENDING.equals(c.getStatus())) {
            throw new IllegalArgumentException("已审核的问答不能再修改，请到 FAQ 里修改");
        }
        String q = question == null ? "" : question.strip();
        String a = answer == null ? "" : answer.strip();
        if (q.isEmpty() || a.isEmpty()) {
            throw new IllegalArgumentException("问题和答案都不能为空");
        }
        if (q.length() > MAX_QUESTION_CHARS || a.length() > MAX_ANSWER_CHARS) {
            throw new IllegalArgumentException("问题最多 " + MAX_QUESTION_CHARS + " 字，答案最多 " + MAX_ANSWER_CHARS + " 字");
        }
        c.setQuestion(q);
        c.setAnswer(a);
        if (imageUrls != null) {
            c.setImageUrls(imagesJson(imageUrls));
        }
        c.setDuplicateFaqId(existingFaqKeys(kbId).get(FaqImportService.questionKey(q)));
        return candidateRepository.save(c);
    }

    /**
     * 审核通过：写入 FAQ。mode 为 SKIP（已有同问题时跳过，默认）或 OVERWRITE（覆盖已有答案）。
     * 每条单独处理，一条失败不影响其它
     */
    public Map<String, Object> approve(String kbId, Collection<String> ids, String mode, String category, CurrentActor actor) {
        manageable(kbId, actor);
        String m = mode == null || mode.isBlank() ? FaqImportService.MODE_SKIP : mode.trim().toUpperCase();
        if (!FaqImportService.MODE_SKIP.equals(m) && !FaqImportService.MODE_OVERWRITE.equals(m)) {
            throw new IllegalArgumentException("同问题处理方式只能是跳过或覆盖");
        }
        String cat = category == null || category.isBlank() ? DEFAULT_CATEGORY : limit(category.strip(), 50);
        List<KnowledgeQaCandidate> list = pendingByIds(kbId, ids);
        int created = 0, updated = 0, skipped = 0, failed = 0;
        List<String> errors = new ArrayList<>();
        for (KnowledgeQaCandidate c : list) {
            try {
                CreateFaqRequest req = new CreateFaqRequest();
                req.setQuestion(c.getQuestion());
                req.setAnswer(c.getAnswer());
                req.setCategory(cat);
                List<String> imgs = images(c);
                if (!imgs.isEmpty()) {
                    req.setImageUrls(imgs);
                }
                FaqImportService.ApiUpsertResult r = faqImportService.upsertForApi(kbId, req, m);
                switch (r.action()) {
                    case FaqImportService.ACTION_CREATED -> created++;
                    case FaqImportService.ACTION_UPDATED -> updated++;
                    default -> skipped++;
                }
                c.setStatus(KnowledgeQaCandidate.APPROVED);
                c.setFaqId(r.faqId());
                c.setReviewedBy(actor.getUserId());
                c.setReviewedAt(LocalDateTime.now());
                candidateRepository.save(c);
            } catch (Exception e) {
                failed++;
                if (errors.size() < 5) {
                    errors.add("「" + limit(c.getQuestion(), 30) + "」" + e.getMessage());
                }
            }
        }
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("total", list.size());
        v.put("created", created);
        v.put("updated", updated);
        v.put("skipped", skipped);
        v.put("failed", failed);
        v.put("errors", errors);
        return v;
    }

    @Transactional
    public int reject(String kbId, Collection<String> ids, CurrentActor actor) {
        manageable(kbId, actor);
        List<KnowledgeQaCandidate> list = pendingByIds(kbId, ids);
        for (KnowledgeQaCandidate c : list) {
            c.setStatus(KnowledgeQaCandidate.REJECTED);
            c.setReviewedBy(actor.getUserId());
            c.setReviewedAt(LocalDateTime.now());
        }
        candidateRepository.saveAll(list);
        return list.size();
    }

    // ==================== 内部 ====================

    private List<KnowledgeQaCandidate> pendingByIds(String kbId, Collection<String> ids) {
        if (ids == null || ids.isEmpty()) {
            throw new IllegalArgumentException("请选择要处理的问答");
        }
        if (ids.size() > 500) {
            throw new IllegalArgumentException("一次最多处理 500 条");
        }
        return candidateRepository.findByKnowledgeBaseIdAndIdIn(kbId, ids).stream()
                .filter(c -> KnowledgeQaCandidate.PENDING.equals(c.getStatus()))
                .toList();
    }

    /** 已有 FAQ 的问题 → FAQ ID（按归一化问题匹配） */
    private Map<String, String> existingFaqKeys(String kbId) {
        Map<String, String> map = new HashMap<>();
        for (Object[] row : faqRepository.findIdAndQuestionByKnowledgeBaseId(kbId)) {
            String key = FaqImportService.questionKey((String) row[1]);
            if (!key.isEmpty()) {
                map.putIfAbsent(key, (String) row[0]);
            }
        }
        return map;
    }

    /** 父子分块按父块取原文；普通分块把相邻小块拼到约 1500 字，减少调用次数 */
    List<Unit> units(KnowledgeDocument doc) {
        if (doc.getExternalDocId() == null || doc.getExternalDocId().isBlank()) {
            return List.of();
        }
        List<Unit> units = new ArrayList<>();
        Set<String> parents = new HashSet<>();
        StringBuilder pending = new StringBuilder();
        String pendingTitle = null;
        for (var r : chunkRepository.findUnitRowsByDocumentId(doc.getExternalDocId())) {
            if (r.getParentChunkId() != null) {
                if (!parents.add(r.getParentChunkId())) {
                    continue;
                }
                flush(units, pending, pendingTitle);
                pendingTitle = null;
                String text = r.getParentContent() != null && !r.getParentContent().isBlank() ? r.getParentContent() : r.getContent();
                if (text != null && !text.isBlank()) {
                    units.add(new Unit(r.getContextTitle(), text.strip()));
                }
                continue;
            }
            String text = r.getContent() == null ? "" : r.getContent().strip();
            if (text.isEmpty()) {
                continue;
            }
            if (pending.length() > 0 && pending.length() + text.length() > UNIT_TARGET_CHARS) {
                flush(units, pending, pendingTitle);
                pendingTitle = null;
            }
            if (pendingTitle == null) {
                pendingTitle = r.getContextTitle();
            }
            if (pending.length() > 0) {
                pending.append("\n\n");
            }
            pending.append(text);
        }
        flush(units, pending, pendingTitle);
        return units;
    }

    private static void flush(List<Unit> units, StringBuilder pending, String title) {
        if (pending.length() > 0) {
            units.add(new Unit(title, pending.toString()));
            pending.setLength(0);
        }
    }

    static List<Map<String, Object>> messages(Unit unit, int maxPerUnit) {
        String sys = "你是知识库整理助手。根据给出的资料片段，整理出顾客最可能问的问题和对应的答案。要求：\n"
                + "1. 只使用片段里的信息，不补充、不推测；片段里没有的内容不要写。\n"
                + "2. 答案要完整、能直接回答顾客，保留原文中的名称、位置、铺位号、时间、价格、电话等信息，数字原样照抄。\n"
                + "3. 每个问题只问一件事，用顾客的口吻，简短自然。\n"
                + "4. 意思相同的问题只出一条，不要重复。\n"
                + "5. 片段没有可以整理的内容时返回 []。\n"
                + "6. 最多 " + maxPerUnit + " 条。只输出 JSON 数组，格式：[{\"question\":\"...\",\"answer\":\"...\"}]，不要输出其他内容。";
        String user = (unit.title() == null || unit.title().isBlank() ? "" : "资料来源：" + unit.title() + "\n")
                + "资料片段：\n" + unit.text();
        return List.of(Map.of("role", "system", "content", sys), Map.of("role", "user", "content", user));
    }

    private static ChatGeneration generation() {
        ChatGeneration g = new ChatGeneration();
        g.setTemperature(0.1);
        g.setMaxTokens(1600);
        g.setThinking(Boolean.FALSE);
        return g;
    }

    /** 从模型回复里取出 JSON 数组；容忍代码块包裹、前后多余文字和 q/a 字段名 */
    static List<ExtractedQa> parse(String content, int max) {
        List<ExtractedQa> out = new ArrayList<>();
        if (content == null) {
            return out;
        }
        String text = content.replaceAll("(?s)<think>.*?</think>", "").strip();
        int start = text.indexOf('[');
        int end = text.lastIndexOf(']');
        if (start < 0 || end <= start) {
            if (text.contains("[]") || text.isEmpty()) {
                return out;
            }
            throw new IllegalStateException("模型没有按要求返回 JSON：" + limit(text, 80));
        }
        JsonNode arr;
        try {
            arr = JSON.readTree(text.substring(start, end + 1));
        } catch (Exception e) {
            throw new IllegalStateException("模型返回的 JSON 无法解析");
        }
        if (!arr.isArray()) {
            return out;
        }
        for (JsonNode n : arr) {
            if (out.size() >= max) {
                break;
            }
            String q = firstText(n, "question", "q", "问题");
            String a = firstText(n, "answer", "a", "答案");
            if (q.isEmpty() || a.isEmpty()) {
                continue;
            }
            out.add(new ExtractedQa(limit(q, MAX_QUESTION_CHARS), limit(a, MAX_ANSWER_CHARS)));
        }
        return out;
    }

    static final int MAX_IMAGES = KnowledgeBaseService.MAX_FAQ_IMAGES;

    /** 只收站内上传的图片和 http(s) 图片地址，最多 9 张 */
    static String imagesJson(List<String> urls) {
        List<String> clean = new ArrayList<>();
        for (String u : urls) {
            if (u == null || u.isBlank()) {
                continue;
            }
            String s = u.strip();
            if (!s.startsWith("/uploads/") && !s.startsWith("http://") && !s.startsWith("https://")) {
                throw new IllegalArgumentException("图片地址不正确：" + limit(s, 60));
            }
            if (s.length() > 1000) {
                throw new IllegalArgumentException("图片地址太长");
            }
            if (!clean.contains(s)) {
                clean.add(s);
            }
        }
        if (clean.size() > MAX_IMAGES) {
            throw new IllegalArgumentException("每条问答最多 " + MAX_IMAGES + " 张图片");
        }
        if (clean.isEmpty()) {
            return null;
        }
        try {
            return JSON.writeValueAsString(clean);
        } catch (Exception e) {
            throw new IllegalArgumentException("图片地址格式不正确");
        }
    }

    static List<String> images(KnowledgeQaCandidate c) {
        List<String> out = new ArrayList<>();
        if (c.getImageUrls() == null || c.getImageUrls().isBlank()) {
            return out;
        }
        try {
            JSON.readTree(c.getImageUrls()).forEach(n -> out.add(n.asText()));
        } catch (Exception ignored) {
            // 损坏时视为没有配图
        }
        return out;
    }

    private static String firstText(JsonNode n, String... fields) {
        for (String f : fields) {
            JsonNode v = n.get(f);
            if (v != null && v.isTextual() && !v.asText().isBlank()) {
                return v.asText().strip();
            }
        }
        return "";
    }

    private static String limit(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }

    private KnowledgeBase viewable(String kbId, CurrentActor actor) {
        KnowledgeBase kb = knowledgeBaseRepository.findById(kbId)
                .orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        if (actor == null || !authorizationService.canViewKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权查看该知识库");
        }
        return kb;
    }

    private KnowledgeBase manageable(String kbId, CurrentActor actor) {
        KnowledgeBase kb = knowledgeBaseRepository.findById(kbId)
                .orElseThrow(() -> new IllegalArgumentException("知识库不存在: " + kbId));
        if (actor == null || !authorizationService.canManageKnowledgeBase(actor, kb)) {
            throw new IllegalStateException("权限不足：您无权修改该知识库");
        }
        return kb;
    }

    private KnowledgeDocument document(KnowledgeBase kb, String docId) {
        KnowledgeDocument doc = documentRepository.findById(docId)
                .orElseThrow(() -> new IllegalArgumentException("文档不存在: " + docId));
        if (!kb.getId().equals(doc.getKnowledgeBaseId())) {
            throw new IllegalArgumentException("文档不属于该知识库");
        }
        return doc;
    }
}
