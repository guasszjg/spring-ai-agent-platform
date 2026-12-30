package com.shimeta.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.SecretCrypto;
import com.shimeta.repository.UserRepository;
import com.shimeta.security.CurrentActor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 工作流告警：每分钟看一次上线工作流的最近运行，超过阈值就记一条并发到值班群。同一类 30 分钟只报一次。 */
@Service
public class WorkflowAlertService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowAlertService.class);
    static final int MIN_RUNS = 5;
    private static final int QUIET_MINUTES = 30;

    public record Config(boolean enabled, int errorRate, int slowSeconds, int nodeErrors, String webhook) {
        static final Config DEFAULT = new Config(false, 20, 10, 5, "");
    }

    public record Event(String kind, String message, LocalDateTime at) {
    }

    /** 页面看到的：机器人地址不回显 */
    public record View(boolean enabled, int errorRate, int slowSeconds, int nodeErrors, boolean hasWebhook,
                       List<Event> events) {
    }

    public record Save(boolean enabled, int errorRate, int slowSeconds, int nodeErrors, String webhook,
                       boolean clearWebhook) {
    }

    record Alarm(String kind, String message) {
    }

    private final WorkflowAlertRepository alerts;
    private final WorkflowAlertEventRepository events;
    private final WorkflowRunRepository runs;
    private final WorkflowRecordRepository workflows;
    private final WorkflowVersionRepository versions;
    private final WorkflowResources resources;
    private final UserRepository users;
    private final SecretCrypto crypto;
    private final HandoffNotifier notifier;
    private final ObjectMapper json = new ObjectMapper();

    public WorkflowAlertService(WorkflowAlertRepository alerts, WorkflowAlertEventRepository events,
                                WorkflowRunRepository runs, WorkflowRecordRepository workflows,
                                WorkflowVersionRepository versions, WorkflowResources resources,
                                UserRepository users, SecretCrypto crypto, HandoffNotifier notifier) {
        this.alerts = alerts;
        this.events = events;
        this.runs = runs;
        this.workflows = workflows;
        this.versions = versions;
        this.resources = resources;
        this.users = users;
        this.crypto = crypto;
        this.notifier = notifier;
    }

    private Config config(String workflowId) {
        return alerts.findById(workflowId).map(this::read).orElse(Config.DEFAULT);
    }

    private Config read(WorkflowAlert alert) {
        try {
            return json.readValue(crypto.decrypt(alert.getConfigCipher()), Config.class);
        } catch (JsonProcessingException e) {
            return Config.DEFAULT;
        }
    }

    /** 调用方负责先校验工作流归属 */
    public View view(String workflowId) {
        Config c = config(workflowId);
        return new View(c.enabled(), c.errorRate(), c.slowSeconds(), c.nodeErrors(),
                c.webhook() != null && !c.webhook().isBlank(),
                events.findTop20ByWorkflowIdOrderByCreatedAtDesc(workflowId).stream()
                        .map(e -> new Event(e.getKind(), e.getMessage(), e.getCreatedAt())).toList());
    }

    public View save(String workflowId, Save request) {
        String webhook = request.webhook() == null ? "" : request.webhook().strip();
        if (!webhook.isEmpty() && !HandoffNotifier.allowed(webhook)) {
            throw new IllegalArgumentException("只支持飞书、钉钉、企业微信的群机器人地址");
        }
        if (webhook.isEmpty() && !request.clearWebhook()) {
            webhook = config(workflowId).webhook();
        }
        Config next = new Config(request.enabled(), clamp(request.errorRate(), 1, 100),
                clamp(request.slowSeconds(), 1, 600), clamp(request.nodeErrors(), 1, 100), webhook);
        try {
            alerts.save(new WorkflowAlert(workflowId, crypto.encrypt(json.writeValueAsString(next))));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("告警设置保存失败", e);
        }
        return view(workflowId);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void check() {
        for (WorkflowAlert alert : alerts.findAll()) {
            try {
                check(alert.getWorkflowId(), read(alert), LocalDateTime.now());
            } catch (RuntimeException e) {
                log.warn("工作流告警检查失败 {}: {}", alert.getWorkflowId(), e.getMessage());
            }
        }
    }

    void check(String workflowId, Config config, LocalDateTime now) {
        if (!config.enabled()) {
            return;
        }
        WorkflowRecord record = workflows.findById(workflowId).orElse(null);
        if (record == null || !WorkflowRecord.ONLINE.equals(record.getReleaseState())) {
            return;
        }
        List<WorkflowRun> recent = runs.findTop200ByWorkflowIdAndChannelNotAndStartedAtAfterOrderByStartedAtDesc(
                workflowId, "debug", now.minusHours(1));
        for (Alarm alarm : evaluate(config, recent, now, dependencyIssues(record))) {
            boolean quiet = events.findFirstByWorkflowIdAndKindOrderByCreatedAtDesc(workflowId, alarm.kind())
                    .map(e -> e.getCreatedAt().isAfter(now.minusMinutes(QUIET_MINUTES))).orElse(false);
            if (quiet) {
                continue;
            }
            events.save(new WorkflowAlertEvent(workflowId, alarm.kind(), alarm.message(), now));
            if (config.webhook() != null && !config.webhook().isBlank()) {
                notifier.sendText(config.webhook(), "【工作流告警】" + record.getName() + "\n" + alarm.message());
            }
        }
    }

    /** @param recent 最近 1 小时的运行，新的在前 */
    static List<Alarm> evaluate(Config config, List<WorkflowRun> recent, LocalDateTime now, List<String> dependencies) {
        List<Alarm> out = new ArrayList<>();
        List<WorkflowRun> window = recent.stream().filter(r -> r.getStartedAt().isAfter(now.minusMinutes(10))).toList();
        if (window.size() >= MIN_RUNS) {
            long bad = window.stream().filter(r -> WorkflowRun.ERROR.equals(r.getStatus())
                    || WorkflowRun.FAILED.equals(r.getStatus())).count();
            long rate = Math.round(bad * 100.0 / window.size());
            if (rate > config.errorRate()) {
                out.add(new Alarm("ERROR_RATE", "最近 10 分钟出错率 " + rate + "%（" + bad + "/" + window.size() + "）"));
            }
            List<Long> durations = window.stream().map(WorkflowRun::getDurationMs).sorted().toList();
            long p95 = durations.get((int) Math.ceil(durations.size() * 0.95) - 1);
            if (p95 > config.slowSeconds() * 1000L) {
                out.add(new Alarm("SLOW", "最近 10 分钟 95% 耗时 " + p95 / 1000 + " 秒"));
            }
        }
        // 某个节点最近连续出错
        Map<String, Integer> streak = new LinkedHashMap<>();
        Set<String> broken = new HashSet<>();
        ObjectMapper mapper = new ObjectMapper();
        for (WorkflowRun run : recent) {
            for (WorkflowExecutor.Step step : WorkflowRunService.steps(mapper, run)) {
                if (broken.contains(step.nodeId())) {
                    continue;
                }
                if ("error".equals(step.port())) {
                    streak.merge(step.nodeId(), 1, Integer::sum);
                } else {
                    broken.add(step.nodeId());
                }
            }
        }
        streak.forEach((node, count) -> {
            if (count >= config.nodeErrors()) {
                out.add(new Alarm("NODE", "节点 " + node + " 连续出错 " + count + " 次"));
            }
        });
        if (!dependencies.isEmpty()) {
            out.add(new Alarm("DEPENDENCY", "线上版本依赖失效：" + dependencies.get(0)));
        }
        return out;
    }

    private List<String> dependencyIssues(WorkflowRecord record) {
        var owner = users.findById(record.getOwnerId()).orElse(null);
        var version = versions.findById(record.getOnlineVersionId()).orElse(null);
        if (owner == null || version == null) {
            return List.of();
        }
        try {
            return resources.issues(json.readValue(version.getDefinition(), WorkflowDefinition.class),
                            new CurrentActor(owner.getId(), owner.getUsername(), com.shimeta.model.UserRole.fromRaw(owner.getRole())))
                    .stream().map(WorkflowValidator.Issue::message).toList();
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }
}
