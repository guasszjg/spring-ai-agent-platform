package com.shimeta.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.PageResult;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** 运行记录：写入（异步、脱敏）、查询、统计和过期清理。调用方负责先校验工作流归属。 */
@Service
public class WorkflowRunService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowRunService.class);
    static final int SUMMARY = 500;
    private static final int STATS_LIMIT = 20000;

    private static final Pattern ID_CARD = Pattern.compile("(?<!\\d)(\\d{6})\\d{8}(\\d{3}[\\dXx])(?!\\d)");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d)\\d{4}(\\d{4})(?!\\d)");
    private static final Pattern SECRET = Pattern.compile("(?i)\\b(sk-[a-z0-9_-]{4})[a-z0-9_-]{8,}|(bearer\\s+)[a-z0-9._-]{8,}");

    /** 一条待写的记录 */
    public record Entry(String workflowId, Integer versionNo, String channel, String conversationId, String account,
                        String message, WorkflowExecutor.Result result, String failure, boolean stopped,
                        long durationMs, LocalDateTime startedAt, String messageId) {
        public Entry(String workflowId, Integer versionNo, String channel, String conversationId, String account,
                     String message, WorkflowExecutor.Result result, String failure, boolean stopped,
                     long durationMs, LocalDateTime startedAt) {
            this(workflowId, versionNo, channel, conversationId, account, message, result, failure, stopped,
                    durationMs, startedAt, null);
        }
    }

    public record Filter(String status, String channel, Integer version, String node, String keyword,
                         LocalDate from, LocalDate to, String feedback) {
        public Filter(String status, String channel, Integer version, String node, String keyword,
                      LocalDate from, LocalDate to) {
            this(status, channel, version, node, keyword, from, to, null);
        }
    }

    public record Row(String id, Integer version, String channel, String account, String status, String message,
                      String reply, long durationMs, int tokens, LocalDateTime startedAt, String feedback,
                      String feedbackNote) {
    }

    public record Detail(Row row, String conversationId, String error, List<WorkflowExecutor.Step> steps) {
    }

    public record Day(LocalDate date, long total, long failed) {
    }

    public record Exit(String nodeId, String type, String port, long count) {
    }

    public record Group(String key, long total, long failed, long avgMs) {
    }

    /** bad：出错或被点踩的次数 */
    public record Question(String message, long total, long bad) {
    }

    public record Stats(long total, double successRate, long avgMs, long p95Ms, long promptTokens,
                        long completionTokens, List<Day> days, List<Exit> exits, long up, long down,
                        List<Group> channels, List<Group> versions, List<Question> questions, List<Row> complaints) {
    }

    public record NodeStat(String nodeId, long count, long errors, long avgMs) {
    }

    public record EdgeStat(String source, String port, String target, long count) {
    }

    public record NodeStats(long total, List<NodeStat> nodes, List<EdgeStat> edges) {
    }

    private final WorkflowRunRepository runs;
    private final int keepDays;
    private final Executor writer;
    private final ObjectMapper json = new ObjectMapper();

    @org.springframework.beans.factory.annotation.Autowired
    public WorkflowRunService(WorkflowRunRepository runs, @Value("${app.workflow.run-log-days:30}") int keepDays) {
        this(runs, keepDays, singleThread());
    }

    WorkflowRunService(WorkflowRunRepository runs, int keepDays, Executor writer) {
        this.runs = runs;
        this.keepDays = keepDays;
        this.writer = writer;
    }

    /** 队列满时丢日志，不拖慢回答 */
    private static Executor singleThread() {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1000), task -> {
            Thread thread = new Thread(task, "workflow-run-log");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.DiscardPolicy());
    }

    public void record(Entry entry) {
        writer.execute(() -> {
            try {
                runs.save(toRun(entry));
            } catch (RuntimeException e) {
                log.warn("工作流运行记录写入失败: {}", e.getMessage());
            }
        });
    }

    private WorkflowRun toRun(Entry e) {
        var result = e.result();
        List<WorkflowExecutor.Step> steps = result == null ? List.of() : result.path().stream()
                .map(s -> new WorkflowExecutor.Step(s.nodeId(), s.type(), s.port(), summary(s.detail()), s.ms()))
                .toList();
        String status = e.failure() != null ? WorkflowRun.FAILED
                : e.stopped() ? WorkflowRun.STOPPED
                : steps.stream().anyMatch(s -> "error".equals(s.port())) ? WorkflowRun.ERROR : WorkflowRun.SUCCESS;
        StringBuilder path = new StringBuilder(",");
        steps.forEach(s -> path.append(s.nodeId()).append(','));
        String text;
        try {
            text = json.writeValueAsString(steps);
        } catch (JsonProcessingException ex) {
            text = "[]";
        }
        WorkflowRun run = new WorkflowRun("run-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20),
                e.workflowId(), e.versionNo(), cut(e.channel() == null ? "api" : e.channel(), 16),
                cut(e.conversationId(), 100), cut(e.account(), 100), status, summary(e.failure()),
                summary(e.message()), summary(result == null ? null : result.reply()), path.toString(), text,
                e.durationMs(), result == null ? 0 : result.promptTokens(),
                result == null ? 0 : result.completionTokens(), e.startedAt());
        run.setMessageId(cut(e.messageId(), 40));
        return run;
    }

    /** 点赞点踩。account 必须和这一轮的一致，别人的回答不能评 */
    public boolean feedback(String workflowId, String messageId, String account, String rating, String note) {
        WorkflowRun run = runs.findFirstByWorkflowIdAndMessageId(workflowId, messageId).orElse(null);
        if (run == null || !java.util.Objects.equals(run.getAccount(), cut(account, 100))) {
            return false;
        }
        run.rate(rating, summary(note));
        runs.save(run);
        return true;
    }

    /** 先脱敏再截断，避免截断后号码匹配不上 */
    public static String summary(String text) {
        if (text == null) {
            return null;
        }
        String s = ID_CARD.matcher(text).replaceAll("$1********$2");
        s = PHONE.matcher(s).replaceAll("$1****$2");
        s = SECRET.matcher(s).replaceAll("$1$2****");
        return cut(s, SUMMARY);
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    public PageResult<Row> list(String workflowId, Filter filter, int page, int size) {
        var result = runs.findAll(where(workflowId, filter),
                PageRequest.of(Math.max(1, page) - 1, Math.max(1, Math.min(50, size)),
                        Sort.by(Sort.Direction.DESC, "startedAt")));
        return new PageResult<>(result.getContent().stream().map(WorkflowRunService::row).toList(),
                result.getTotalElements(), result.getNumber() + 1, result.getSize());
    }

    public Detail detail(String workflowId, String runId) {
        WorkflowRun run = runs.findById(runId).filter(r -> r.getWorkflowId().equals(workflowId))
                .orElseThrow(() -> new WorkflowException(org.springframework.http.HttpStatus.NOT_FOUND, "记录不存在"));
        return new Detail(row(run), run.getConversationId(), run.getError(), steps(run));
    }

    /** 最近 days 天（含今天）。不指定渠道时不算页面试运行。 */
    public Stats stats(String workflowId, int days, Integer version, String channel) {
        int span = Math.max(1, Math.min(keepDays, days));
        LocalDate today = LocalDate.now();
        Specification<WorkflowRun> spec = where(workflowId,
                new Filter(null, channel, version, null, null, today.minusDays(span - 1L), today));
        if (channel == null || channel.isBlank()) {
            spec = spec.and((root, query, cb) -> cb.notEqual(root.get("channel"), "debug"));
        }
        List<WorkflowRun> rows = runs.findAll(spec,
                PageRequest.of(0, STATS_LIMIT, Sort.by(Sort.Direction.DESC, "startedAt"))).getContent();
        Map<LocalDate, long[]> byDay = new LinkedHashMap<>();
        for (int i = span - 1; i >= 0; i--) {
            byDay.put(today.minusDays(i), new long[2]);
        }
        Map<String, Exit> exits = new LinkedHashMap<>();
        long success = 0, sum = 0, prompt = 0, completion = 0;
        List<Long> durations = new ArrayList<>(rows.size());
        for (WorkflowRun r : rows) {
            boolean ok = WorkflowRun.SUCCESS.equals(r.getStatus()) || WorkflowRun.STOPPED.equals(r.getStatus());
            success += ok ? 1 : 0;
            sum += r.getDurationMs();
            prompt += r.getPromptTokens();
            completion += r.getCompletionTokens();
            durations.add(r.getDurationMs());
            long[] day = byDay.get(r.getStartedAt().toLocalDate());
            if (day != null) {
                day[0]++;
                day[1] += ok ? 0 : 1;
            }
            for (WorkflowExecutor.Step s : steps(r)) {
                if (s.port() != null && !"next".equals(s.port())) {
                    exits.merge(s.nodeId() + "|" + s.port(), new Exit(s.nodeId(), s.type(), s.port(), 1),
                            (a, b) -> new Exit(a.nodeId(), a.type(), a.port(), a.count() + 1));
                }
            }
        }
        durations.sort(null);
        int n = durations.size();
        return new Stats(n, n == 0 ? 0 : (double) success / n, n == 0 ? 0 : sum / n,
                n == 0 ? 0 : durations.get((int) Math.ceil(n * 0.95) - 1), prompt, completion,
                byDay.entrySet().stream().map(e -> new Day(e.getKey(), e.getValue()[0], e.getValue()[1])).toList(),
                exits.values().stream().sorted((a, b) -> a.nodeId().equals(b.nodeId())
                        ? Long.compare(b.count(), a.count()) : a.nodeId().compareTo(b.nodeId())).toList(),
                rows.stream().filter(r -> "up".equals(r.getFeedback())).count(),
                rows.stream().filter(r -> "down".equals(r.getFeedback())).count(),
                groups(rows, WorkflowRun::getChannel),
                groups(rows, r -> r.getVersionNo() == null ? "-" : String.valueOf(r.getVersionNo())),
                questions(rows),
                rows.stream().filter(r -> "down".equals(r.getFeedback())).limit(10).map(WorkflowRunService::row).toList());
    }

    private static boolean failed(WorkflowRun r) {
        return WorkflowRun.ERROR.equals(r.getStatus()) || WorkflowRun.FAILED.equals(r.getStatus());
    }

    private static List<Group> groups(List<WorkflowRun> rows, java.util.function.Function<WorkflowRun, String> key) {
        Map<String, long[]> sums = new LinkedHashMap<>();
        for (WorkflowRun r : rows) {
            long[] s = sums.computeIfAbsent(key.apply(r), k -> new long[3]);
            s[0]++;
            s[1] += failed(r) ? 1 : 0;
            s[2] += r.getDurationMs();
        }
        return sums.entrySet().stream()
                .map(e -> new Group(e.getKey(), e.getValue()[0], e.getValue()[1], e.getValue()[2] / e.getValue()[0]))
                .sorted((a, b) -> Long.compare(b.total(), a.total())).toList();
    }

    /** 问得最多的 10 句（去掉空格和句末标点后算同一句） */
    private static List<Question> questions(List<WorkflowRun> rows) {
        Map<String, long[]> sums = new LinkedHashMap<>();
        Map<String, String> text = new LinkedHashMap<>();
        for (WorkflowRun r : rows) {
            if (r.getMessage() == null || r.getMessage().isBlank()) {
                continue;
            }
            String key = r.getMessage().toLowerCase().replaceAll("[\\s?？。.!！~～]+", "");
            text.putIfAbsent(key, r.getMessage());
            long[] s = sums.computeIfAbsent(key, k -> new long[2]);
            s[0]++;
            s[1] += failed(r) || "down".equals(r.getFeedback()) ? 1 : 0;
        }
        return sums.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue()[0], a.getValue()[0])).limit(10)
                .map(e -> new Question(text.get(e.getKey()), e.getValue()[0], e.getValue()[1])).toList();
    }

    /** 画布热力图：每个节点的次数、出错、平均耗时，和每条连线走了多少次 */
    public NodeStats nodeStats(String workflowId, int days, Integer version) {
        int span = Math.max(1, Math.min(keepDays, days));
        LocalDate today = LocalDate.now();
        Specification<WorkflowRun> spec = where(workflowId,
                new Filter(null, null, version, null, null, today.minusDays(span - 1L), today))
                .and((root, query, cb) -> cb.notEqual(root.get("channel"), "debug"));
        List<WorkflowRun> rows = runs.findAll(spec,
                PageRequest.of(0, STATS_LIMIT, Sort.by(Sort.Direction.DESC, "startedAt"))).getContent();
        Map<String, long[]> nodes = new LinkedHashMap<>();
        Map<List<String>, Long> edges = new LinkedHashMap<>();
        for (WorkflowRun run : rows) {
            List<WorkflowExecutor.Step> steps = steps(run);
            for (int i = 0; i < steps.size(); i++) {
                var step = steps.get(i);
                long[] s = nodes.computeIfAbsent(step.nodeId(), k -> new long[3]);
                s[0]++;
                s[1] += "error".equals(step.port()) ? 1 : 0;
                s[2] += step.ms();
                if (i + 1 < steps.size() && step.port() != null) {
                    edges.merge(List.of(step.nodeId(), step.port(), steps.get(i + 1).nodeId()), 1L, Long::sum);
                }
            }
        }
        return new NodeStats(rows.size(),
                nodes.entrySet().stream().map(e -> new NodeStat(e.getKey(), e.getValue()[0], e.getValue()[1],
                        e.getValue()[2] / e.getValue()[0])).toList(),
                edges.entrySet().stream().map(e -> new EdgeStat(e.getKey().get(0), e.getKey().get(1),
                        e.getKey().get(2), e.getValue())).toList());
    }

    @Scheduled(cron = "0 30 3 * * *")
    public void purge() {
        int removed = runs.deleteBefore(LocalDateTime.now().minusDays(keepDays));
        if (removed > 0) {
            log.info("清理过期工作流运行记录 {} 条", removed);
        }
    }

    private static Specification<WorkflowRun> where(String workflowId, Filter f) {
        return (root, query, cb) -> {
            List<Predicate> all = new ArrayList<>();
            all.add(cb.equal(root.get("workflowId"), workflowId));
            if (f.status() != null && !f.status().isBlank()) {
                all.add(cb.equal(root.get("status"), f.status()));
            }
            if (f.feedback() != null && !f.feedback().isBlank()) {
                all.add(cb.equal(root.get("feedback"), f.feedback()));
            }
            if (f.channel() != null && !f.channel().isBlank()) {
                all.add(cb.equal(root.get("channel"), f.channel()));
            }
            if (f.version() != null) {
                all.add(cb.equal(root.get("versionNo"), f.version()));
            }
            if (f.node() != null && !f.node().isBlank()) {
                all.add(cb.like(root.get("path"), "%," + escape(f.node().strip()) + ",%", '\\'));
            }
            if (f.keyword() != null && !f.keyword().isBlank()) {
                String like = "%" + escape(f.keyword().strip().toLowerCase()) + "%";
                all.add(cb.or(cb.like(cb.lower(root.get("message")), like, '\\'),
                        cb.like(cb.lower(root.get("reply")), like, '\\')));
            }
            if (f.from() != null) {
                all.add(cb.greaterThanOrEqualTo(root.get("startedAt"), f.from().atStartOfDay()));
            }
            if (f.to() != null) {
                all.add(cb.lessThan(root.get("startedAt"), f.to().plusDays(1).atStartOfDay()));
            }
            return cb.and(all.toArray(Predicate[]::new));
        };
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static Row row(WorkflowRun r) {
        return new Row(r.getId(), r.getVersionNo(), r.getChannel(), r.getAccount(), r.getStatus(), r.getMessage(),
                r.getReply(), r.getDurationMs(), r.getPromptTokens() + r.getCompletionTokens(), r.getStartedAt(),
                r.getFeedback(), r.getFeedbackNote());
    }

    private List<WorkflowExecutor.Step> steps(WorkflowRun run) {
        return steps(json, run);
    }

    static List<WorkflowExecutor.Step> steps(ObjectMapper json, WorkflowRun run) {
        if (run.getSteps() == null) {
            return List.of();
        }
        try {
            return json.readValue(run.getSteps(), new TypeReference<>() {
            });
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }
}
