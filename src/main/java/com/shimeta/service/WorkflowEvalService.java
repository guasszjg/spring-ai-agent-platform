package com.shimeta.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.security.CurrentActor;
import com.shimeta.workflow.WorkflowDefinition;
import com.shimeta.workflow.WorkflowEvalCase;
import com.shimeta.workflow.WorkflowEvalCaseRepository;
import com.shimeta.workflow.WorkflowEvalRun;
import com.shimeta.workflow.WorkflowEvalRunRepository;
import com.shimeta.workflow.WorkflowException;
import com.shimeta.workflow.WorkflowExecutor;
import com.shimeta.workflow.WorkflowRecordRepository;
import com.shimeta.workflow.WorkflowVersion;
import com.shimeta.workflow.WorkflowVersionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 工作流评测：一套题对某个版本或草稿跑一遍。工具和 HTTP 请求走模拟结果，不写会话和运行记录。
 * 调用方负责先校验工作流归属。
 */
@Service
public class WorkflowEvalService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowEvalService.class);
    static final int MAX_CASES = 200;

    public record CaseRequest(String question, String mustContain, String mustExclude, String expectedNode,
                              String referenceAnswer) {
    }

    public record CaseView(String id, String question, String mustContain, String mustExclude, String expectedNode,
                           String referenceAnswer) {
    }

    public record RunView(String id, Integer version, String status, int total, int passed, String error,
                          String createdBy, LocalDateTime createdAt) {
    }

    public record CaseResult(String caseId, String question, boolean pass, String reason, String reply,
                             List<String> path, long ms) {
    }

    public record RunDetail(RunView run, List<CaseResult> results) {
    }

    public record Overview(List<CaseView> cases, List<RunView> runs) {
    }

    private final WorkflowEvalCaseRepository cases;
    private final WorkflowEvalRunRepository runs;
    private final WorkflowRecordRepository workflows;
    private final WorkflowVersionRepository versions;
    private final WorkflowChatService runtime;
    private final LlmGatewayService gateway;
    private final ObjectMapper json = new ObjectMapper();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "workflow-eval");
        t.setDaemon(true);
        return t;
    });

    public WorkflowEvalService(WorkflowEvalCaseRepository cases, WorkflowEvalRunRepository runs,
                               WorkflowRecordRepository workflows, WorkflowVersionRepository versions,
                               WorkflowChatService runtime, LlmGatewayService gateway) {
        this.cases = cases;
        this.runs = runs;
        this.workflows = workflows;
        this.versions = versions;
        this.runtime = runtime;
        this.gateway = gateway;
    }

    public Overview overview(String workflowId) {
        return new Overview(cases.findByWorkflowIdOrderByCreatedAtAsc(workflowId).stream().map(WorkflowEvalService::view).toList(),
                runs.findTop20ByWorkflowIdOrderByCreatedAtDesc(workflowId).stream().map(WorkflowEvalService::view).toList());
    }

    public int add(String workflowId, List<CaseRequest> requests) {
        List<CaseRequest> list = requests == null ? List.of() : requests;
        if (list.isEmpty()) {
            throw new IllegalArgumentException("没有题目");
        }
        if (cases.countByWorkflowId(workflowId) + list.size() > MAX_CASES) {
            throw new IllegalArgumentException("每个工作流最多 " + MAX_CASES + " 道题");
        }
        List<WorkflowEvalCase> rows = list.stream().map(r -> {
            WorkflowEvalCase c = new WorkflowEvalCase(UUID.randomUUID().toString(), workflowId);
            apply(c, r);
            return c;
        }).toList();
        cases.saveAll(rows);
        return rows.size();
    }

    public void update(String workflowId, String caseId, CaseRequest request) {
        WorkflowEvalCase c = owned(workflowId, caseId);
        apply(c, request);
        cases.save(c);
    }

    public void delete(String workflowId, String caseId) {
        cases.delete(owned(workflowId, caseId));
    }

    private WorkflowEvalCase owned(String workflowId, String caseId) {
        return cases.findById(caseId).filter(c -> c.getWorkflowId().equals(workflowId))
                .orElseThrow(() -> new WorkflowException(HttpStatus.NOT_FOUND, "题目不存在"));
    }

    private static void apply(WorkflowEvalCase c, CaseRequest r) {
        String question = clip(r.question(), 1000);
        if (question == null) {
            throw new IllegalArgumentException("问题不能为空");
        }
        c.set(question, clip(r.mustContain(), 1000), clip(r.mustExclude(), 1000), clip(r.expectedNode(), 64),
                clip(r.referenceAnswer(), 2000));
    }

    private static String clip(String s, int max) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String t = s.strip();
        return t.length() <= max ? t : t.substring(0, max);
    }

    /** 开始一次评测，versionId 为空跑草稿。后台逐题执行 */
    public synchronized RunView start(CurrentActor actor, String workflowId, String versionId) {
        List<WorkflowEvalCase> list = cases.findByWorkflowIdOrderByCreatedAtAsc(workflowId);
        if (list.isEmpty()) {
            throw new IllegalArgumentException("先加几道题");
        }
        if (runs.findTop20ByWorkflowIdOrderByCreatedAtDesc(workflowId).stream()
                .anyMatch(r -> WorkflowEvalRun.RUNNING.equals(r.getStatus()))) {
            throw new WorkflowException(HttpStatus.CONFLICT, "上一次评测还没跑完");
        }
        Integer versionNo = null;
        String text;
        if (versionId == null || versionId.isBlank()) {
            text = workflows.findById(workflowId).orElseThrow().getDraft();
        } else {
            WorkflowVersion version = versions.findById(versionId)
                    .filter(v -> v.getWorkflowId().equals(workflowId) && !v.isDeleted())
                    .orElseThrow(() -> new IllegalArgumentException("版本不存在"));
            versionNo = version.getVersionNo();
            text = version.getDefinition();
        }
        WorkflowDefinition definition;
        try {
            definition = json.readValue(text, WorkflowDefinition.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("流程数据损坏", e);
        }
        WorkflowEvalRun run = runs.save(new WorkflowEvalRun(UUID.randomUUID().toString(), workflowId, versionNo,
                list.size(), actor.getUsername()));
        RunView view = view(run);
        executor.submit(() -> execute(actor, run, definition, list));
        return view;
    }

    void execute(CurrentActor actor, WorkflowEvalRun run, WorkflowDefinition definition, List<WorkflowEvalCase> list) {
        CurrentActor.set(actor);
        List<CaseResult> results = new ArrayList<>();
        try {
            int passed = 0;
            for (WorkflowEvalCase c : list) {
                CaseResult result = one(actor, run.getWorkflowId(), definition, c);
                results.add(result);
                passed += result.pass() ? 1 : 0;
                // 每题存一次，页面能看到进度
                run.progress(passed, json.writeValueAsString(results));
                runs.save(run);
            }
            run.finish(WorkflowEvalRun.DONE, null);
        } catch (Exception e) {
            log.warn("工作流评测中断: {}", e.getMessage());
            run.finish(WorkflowEvalRun.FAILED, e.getMessage());
        } finally {
            CurrentActor.clear();
            runs.save(run);
        }
    }

    private CaseResult one(CurrentActor actor, String workflowId, WorkflowDefinition definition, WorkflowEvalCase c) {
        long began = System.currentTimeMillis();
        try {
            WorkflowExecutor.Result result = runtime.evaluate(actor, workflowId, definition, c.getQuestion());
            String reason = judge(c, result.reply(), result.path());
            if (reason == null && c.getReferenceAnswer() != null) {
                reason = judgeByModel(c, result.reply());
            }
            return new CaseResult(c.getId(), c.getQuestion(), reason == null, reason, result.reply(),
                    result.path().stream().map(WorkflowExecutor.Step::nodeId).toList(), System.currentTimeMillis() - began);
        } catch (RuntimeException e) {
            return new CaseResult(c.getId(), c.getQuestion(), false, "没跑通：" + e.getMessage(), null, List.of(),
                    System.currentTimeMillis() - began);
        }
    }

    /** 规则判断；返回 null 表示通过。多个词用换行或分号隔开 */
    static String judge(WorkflowEvalCase c, String reply, List<WorkflowExecutor.Step> path) {
        String text = squash(reply);
        if (path.stream().anyMatch(s -> "error".equals(s.port()))) {
            return "有节点走了出错";
        }
        if (text.isEmpty()) {
            return "没有回答";
        }
        for (String word : words(c.getMustContain())) {
            if (!text.contains(squash(word))) {
                return "缺少「" + word + "」";
            }
        }
        for (String word : words(c.getMustExclude())) {
            if (text.contains(squash(word))) {
                return "不该出现「" + word + "」";
            }
        }
        if (c.getExpectedNode() != null && path.stream().noneMatch(s -> c.getExpectedNode().equals(s.nodeId()))) {
            return "没走到节点 " + c.getExpectedNode();
        }
        return null;
    }

    private String judgeByModel(WorkflowEvalCase c, String reply) {
        try {
            var generation = new com.shimeta.model.ChatGeneration();
            generation.setTemperature(0.0);
            generation.setMaxTokens(16);
            var completion = gateway.completeOnce(gateway.resolveBackgroundRoute(null, null), List.of(
                    Map.of("role", "system", "content", "判断实际回答和参考答案的关键信息是否一致。一致只回「是」，否则只回「否」。/no_think"),
                    Map.of("role", "user", "content", "问题：" + c.getQuestion() + "\n参考答案：" + c.getReferenceAnswer()
                            + "\n实际回答：" + reply)), generation, 60_000);
            String answer = completion.content() == null ? "" : completion.content().replaceAll("(?s)<think>.*?</think>", "").strip();
            return answer.startsWith("是") ? null : "和参考答案不一致";
        } catch (RuntimeException e) {
            return "评分模型不可用：" + e.getMessage();
        }
    }

    private static List<String> words(String s) {
        return s == null ? List.of() : Arrays.stream(s.split("[\\n;；]+")).map(String::strip).filter(w -> !w.isEmpty()).toList();
    }

    private static String squash(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    public RunDetail detail(String workflowId, String runId) {
        WorkflowEvalRun run = runs.findById(runId).filter(r -> r.getWorkflowId().equals(workflowId))
                .orElseThrow(() -> new WorkflowException(HttpStatus.NOT_FOUND, "评测记录不存在"));
        List<CaseResult> results = List.of();
        if (run.getResults() != null) {
            try {
                results = json.readValue(run.getResults(), new TypeReference<>() {
                });
            } catch (JsonProcessingException e) {
                log.warn("评测结果读取失败 {}", runId);
            }
        }
        return new RunDetail(view(run), results);
    }

    /** 重启后把没跑完的标记为失败，不然永远开不了下一次 */
    @EventListener(ApplicationReadyEvent.class)
    public void markInterrupted() {
        runs.findByStatus(WorkflowEvalRun.RUNNING).forEach(r -> {
            r.finish(WorkflowEvalRun.FAILED, "服务重启，评测中断");
            runs.save(r);
        });
    }

    private static CaseView view(WorkflowEvalCase c) {
        return new CaseView(c.getId(), c.getQuestion(), c.getMustContain(), c.getMustExclude(), c.getExpectedNode(),
                c.getReferenceAnswer());
    }

    private static RunView view(WorkflowEvalRun r) {
        return new RunView(r.getId(), r.getVersionNo(), r.getStatus(), r.getTotal(), r.getPassed(), r.getError(),
                r.getCreatedBy(), r.getCreatedAt());
    }
}
