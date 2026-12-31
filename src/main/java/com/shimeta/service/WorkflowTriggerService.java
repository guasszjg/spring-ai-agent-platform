package com.shimeta.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.SecretCrypto;
import com.shimeta.workflow.HandoffNotifier;
import com.shimeta.workflow.WorkflowException;
import com.shimeta.workflow.WorkflowTrigger;
import com.shimeta.workflow.WorkflowTriggerRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 定时和 Webhook 触发器。调用方负责先校验工作流归属（只有负责人能管）。 */
@Service
public class WorkflowTriggerService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowTriggerService.class);
    static final int MAX_TRIGGERS = 10;
    /** 定时最密 5 分钟一次，避免一不小心把模型打满 */
    static final Duration MIN_INTERVAL = Duration.ofMinutes(5);

    public record Save(String type, String name, boolean enabled, String cron, String message,
                       Map<String, Object> inputs, String notifyUrl, boolean clearNotify) {
    }

    /** token 只在新建和重置时返回一次 */
    public record View(String id, String type, String name, boolean enabled, String cron, String message,
                       Map<String, Object> inputs, boolean hasNotify, LocalDateTime nextAt, LocalDateTime lastAt,
                       String lastStatus, String token) {
    }

    private final WorkflowTriggerRepository triggers;
    private final WorkflowTaskService tasks;
    private final SecretCrypto crypto;
    private final ObjectMapper json = new ObjectMapper();
    private final SecureRandom random = new SecureRandom();

    public WorkflowTriggerService(WorkflowTriggerRepository triggers, WorkflowTaskService tasks, SecretCrypto crypto) {
        this.triggers = triggers;
        this.tasks = tasks;
        this.crypto = crypto;
    }

    public List<View> list(String workflowId) {
        return triggers.findByWorkflowIdOrderByCreatedAtAsc(workflowId).stream().map(t -> view(t, null)).toList();
    }

    public View create(String workflowId, Save request) {
        if (triggers.findByWorkflowIdOrderByCreatedAtAsc(workflowId).size() >= MAX_TRIGGERS) {
            throw bad("每个工作流最多 " + MAX_TRIGGERS + " 个触发器");
        }
        if (!WorkflowTrigger.SCHEDULE.equals(request.type()) && !WorkflowTrigger.WEBHOOK.equals(request.type())) {
            throw bad("触发器类型只能是定时或 Webhook");
        }
        WorkflowTrigger trigger = new WorkflowTrigger(UUID.randomUUID().toString(), workflowId, request.type());
        String token = null;
        if (WorkflowTrigger.WEBHOOK.equals(request.type())) {
            token = newToken();
            trigger.token(OpenApiKeyService.sha256(token));
        }
        apply(trigger, request);
        return view(triggers.save(trigger), token);
    }

    public View update(String workflowId, String id, Save request) {
        WorkflowTrigger trigger = owned(workflowId, id);
        apply(trigger, request);
        return view(triggers.save(trigger), null);
    }

    public View resetToken(String workflowId, String id) {
        WorkflowTrigger trigger = owned(workflowId, id);
        if (!WorkflowTrigger.WEBHOOK.equals(trigger.getType())) {
            throw bad("只有 Webhook 有地址");
        }
        String token = newToken();
        trigger.token(OpenApiKeyService.sha256(token));
        return view(triggers.save(trigger), token);
    }

    public void delete(String workflowId, String id) {
        triggers.delete(owned(workflowId, id));
    }

    /** 手动跑一次 */
    public WorkflowTaskService.View runNow(String workflowId, String id) {
        WorkflowTrigger t = owned(workflowId, id);
        return tasks.submit(workflowId, new WorkflowTaskService.Item(t.getMessage(), inputs(t)), origin(t, "schedule"))
                .orTimeout(120, java.util.concurrent.TimeUnit.SECONDS).join();
    }

    /**
     * 收到 Webhook。请求体是 JSON 对象时，message 作为问题，其余字段作为输入变量（覆盖触发器里填的同名值）。
     *
     * @return 任务编号；地址无效返回 null
     */
    public String fire(String token, Map<String, Object> body) {
        if (token == null || token.length() < 20 || token.length() > 100) {
            return null;
        }
        WorkflowTrigger t = triggers.findByTokenHash(OpenApiKeyService.sha256(token)).orElse(null);
        if (t == null || !t.isEnabled()) {
            return null;
        }
        Map<String, Object> inputs = new LinkedHashMap<>(inputs(t));
        String message = t.getMessage();
        if (body != null) {
            for (var e : body.entrySet()) {
                if ("message".equals(e.getKey())) {
                    if (e.getValue() != null) {
                        message = String.valueOf(e.getValue());
                    }
                } else {
                    inputs.put(e.getKey(), e.getValue());
                }
            }
        }
        return tasks.enqueue(t.getWorkflowId(), new WorkflowTaskService.Item(message, inputs), origin(t, "webhook")).id();
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void tick() {
        LocalDateTime now = LocalDateTime.now();
        for (WorkflowTrigger t : triggers.findByTypeAndEnabledTrueAndNextAtLessThanEqual(WorkflowTrigger.SCHEDULE, now)) {
            // 停机期间错过的不补跑
            boolean missed = t.getNextAt().isBefore(now.minusMinutes(5));
            t.next(CronExpression.parse(t.getCron()).next(now));
            triggers.save(t);
            if (missed) {
                continue;
            }
            try {
                tasks.submit(t.getWorkflowId(), new WorkflowTaskService.Item(t.getMessage(), inputs(t)),
                        origin(t, "schedule"));
            } catch (RuntimeException e) {
                log.warn("定时任务没能执行 {}: {}", t.getId(), e.getMessage());
                t.fired("FAILED");
                triggers.save(t);
            }
        }
    }

    private WorkflowTaskService.Origin origin(WorkflowTrigger t, String source) {
        String notify = t.getNotifyCipher() == null ? null : crypto.decrypt(t.getNotifyCipher());
        return new WorkflowTaskService.Origin(source, null, t.getId(), null, notify);
    }

    private void apply(WorkflowTrigger t, Save r) {
        String name = r.name() == null ? "" : r.name().strip();
        if (name.isEmpty() || name.length() > 60) {
            throw bad("名称不能为空，最多 60 字");
        }
        String message = r.message() == null || r.message().isBlank() ? null : r.message().strip();
        if (message != null && message.length() > 2000) {
            throw bad("内容最多 2000 字");
        }
        String cron = null;
        if (WorkflowTrigger.SCHEDULE.equals(t.getType())) {
            cron = r.cron() == null ? "" : r.cron().strip();
            checkCron(cron);
        }
        String notify = t.getNotifyCipher();
        if (r.clearNotify()) {
            notify = null;
        }
        if (r.notifyUrl() != null && !r.notifyUrl().isBlank()) {
            if (!HandoffNotifier.allowed(r.notifyUrl())) {
                throw bad("只支持飞书、钉钉、企业微信的群机器人地址");
            }
            notify = crypto.encrypt(r.notifyUrl().strip());
        }
        String inputs;
        try {
            inputs = json.writeValueAsString(r.inputs() == null ? Map.of() : r.inputs());
        } catch (JsonProcessingException e) {
            throw bad("输入参数格式不对");
        }
        if (inputs.length() > 20_000) {
            throw bad("输入参数太大");
        }
        t.set(name, r.enabled(), cron, message, inputs, notify);
        t.next(cron != null && r.enabled() ? CronExpression.parse(cron).next(LocalDateTime.now()) : null);
    }

    static void checkCron(String cron) {
        CronExpression expression;
        try {
            expression = CronExpression.parse(cron);
        } catch (IllegalArgumentException e) {
            throw bad("时间表达式不对");
        }
        LocalDateTime previous = expression.next(LocalDateTime.now());
        if (previous == null) {
            throw bad("这个时间永远不会到");
        }
        for (int i = 0; i < 24; i++) {
            LocalDateTime next = expression.next(previous);
            if (next == null) {
                return;
            }
            if (Duration.between(previous, next).compareTo(MIN_INTERVAL) < 0) {
                throw bad("定时最密每 5 分钟一次");
            }
            previous = next;
        }
    }

    private WorkflowTrigger owned(String workflowId, String id) {
        return triggers.findById(id).filter(t -> t.getWorkflowId().equals(workflowId))
                .orElseThrow(() -> new WorkflowException(HttpStatus.NOT_FOUND, "触发器不存在"));
    }

    private static WorkflowException bad(String message) {
        return new WorkflowException(HttpStatus.BAD_REQUEST, message);
    }

    private String newToken() {
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private Map<String, Object> inputs(WorkflowTrigger t) {
        if (t.getInputs() == null) {
            return Map.of();
        }
        try {
            return json.readValue(t.getInputs(), new TypeReference<>() {
            });
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    private View view(WorkflowTrigger t, String token) {
        return new View(t.getId(), t.getType(), t.getName(), t.isEnabled(), t.getCron(), t.getMessage(), inputs(t),
                t.getNotifyCipher() != null, t.getNextAt(), t.getLastAt(), t.getLastStatus(), token);
    }
}
