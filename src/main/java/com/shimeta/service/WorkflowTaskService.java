package com.shimeta.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.security.guardrail.ContentGuardService;
import com.shimeta.service.channel.GroupBotPusher;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.GuardrailPolicy;
import com.shimeta.model.PageResult;
import com.shimeta.repository.GuardrailPolicyRepository;
import com.shimeta.repository.UserRepository;
import com.shimeta.security.OpenApiContext;
import com.shimeta.workflow.WorkflowException;
import com.shimeta.workflow.WorkflowRecord;
import com.shimeta.workflow.WorkflowRecordRepository;
import com.shimeta.workflow.WorkflowTask;
import com.shimeta.workflow.WorkflowTaskRepository;
import com.shimeta.workflow.WorkflowTrigger;
import com.shimeta.workflow.WorkflowTriggerRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 不带会话的单次执行。全部用线上版本、按负责人身份跑，内容安全和紧急停用照常生效。
 * 两条线程排队执行，队列满了直接拒绝。
 */
@Service
public class WorkflowTaskService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowTaskService.class);
    public static final int MAX_BATCH = 100;
    private static final int KEEP_DAYS = 30;
    private static final String EMPTY_MESSAGE = "执行任务";

    public record Item(String message, Map<String, Object> inputs) {
    }

    public record View(String id, String source, String batchId, String status, String message,
                       Map<String, Object> inputs, String reply, String error, long tokens, long durationMs,
                       LocalDateTime createdAt) {
    }

    /** 谁发起的：开放接口带凭证上下文，触发器和控制台为空 */
    public record Origin(String source, String batchId, String triggerId, OpenApiContext api, String notifyUrl) {
    }

    private final WorkflowTaskRepository tasks;
    private final WorkflowTriggerRepository triggers;
    private final WorkflowRecordRepository workflows;
    private final WorkflowChatService runtime;
    private final GuardrailPolicyRepository policies;
    private final ContentGuardService contentGuard;
    private final UsageRecorder usage;
    private final UserRepository users;
    private final GroupBotPusher pusher;
    private final ObjectMapper json = new ObjectMapper();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(500), r -> {
        Thread t = new Thread(r, "workflow-task");
        t.setDaemon(true);
        return t;
    });

    public WorkflowTaskService(WorkflowTaskRepository tasks, WorkflowTriggerRepository triggers,
                               WorkflowRecordRepository workflows, WorkflowChatService runtime,
                               GuardrailPolicyRepository policies, ContentGuardService contentGuard,
                               UsageRecorder usage, UserRepository users, GroupBotPusher pusher) {
        this.tasks = tasks;
        this.triggers = triggers;
        this.workflows = workflows;
        this.runtime = runtime;
        this.policies = policies;
        this.contentGuard = contentGuard;
        this.usage = usage;
        this.users = users;
        this.pusher = pusher;
    }

    /** 已排队的任务：编号马上可用，结果等 future */
    public record Submitted(String id, CompletableFuture<View> result) {
    }

    public CompletableFuture<View> submit(String workflowId, Item item, Origin origin) {
        return enqueue(workflowId, item, origin).result();
    }

    /** 排队执行 */
    public Submitted enqueue(String workflowId, Item item, Origin origin) {
        WorkflowRecord record = workflows.findById(workflowId)
                .orElseThrow(() -> new WorkflowException(HttpStatus.NOT_FOUND, "工作流不存在"));
        if (!WorkflowRecord.ONLINE.equals(record.getReleaseState())) {
            throw new WorkflowException(HttpStatus.CONFLICT, "工作流没有上线");
        }
        String message = item == null || item.message() == null || item.message().isBlank()
                ? EMPTY_MESSAGE : item.message().strip();
        if (message.length() > 2000) {
            throw new WorkflowException(HttpStatus.BAD_REQUEST, "内容最多 2000 字");
        }
        Map<String, Object> inputs = item == null || item.inputs() == null ? Map.of() : item.inputs();
        String text = write(inputs);
        if (text.length() > 20_000) {
            throw new WorkflowException(HttpStatus.BAD_REQUEST, "输入参数太大");
        }
        WorkflowTask task = tasks.save(new WorkflowTask("task-" + UUID.randomUUID().toString().replace("-", ""),
                workflowId, origin.source(), origin.batchId(), origin.triggerId(),
                origin.api() == null || origin.api().getKey() == null ? null : origin.api().getKey().getId(),
                message, text));
        try {
            return new Submitted(task.getId(),
                    CompletableFuture.supplyAsync(() -> execute(record, task, message, inputs, origin), executor));
        } catch (RejectedExecutionException e) {
            task.failed("排队的任务太多，请稍后再试", 0);
            tasks.save(task);
            throw new WorkflowException(HttpStatus.TOO_MANY_REQUESTS, "排队的任务太多，请稍后再试");
        }
    }

    public String batch(String workflowId, List<Item> items, String source, OpenApiContext api) {
        if (items == null || items.isEmpty() || items.size() > MAX_BATCH) {
            throw new WorkflowException(HttpStatus.BAD_REQUEST, "一批 1～" + MAX_BATCH + " 条");
        }
        String batchId = "batch-" + UUID.randomUUID().toString().replace("-", "");
        items.forEach(item -> submit(workflowId, item, new Origin(source, batchId, null, api, null)));
        return batchId;
    }

    View execute(WorkflowRecord record, WorkflowTask task, String message, Map<String, Object> inputs, Origin origin) {
        long began = System.currentTimeMillis();
        task.running();
        tasks.save(task);
        List<String> images = new ArrayList<>();
        var owner = users.findById(record.getOwnerId()).orElse(null);
        OpenApiContext context = origin.api() != null ? origin.api() : owner == null ? null
                : new OpenApiContext(task.getId(), null, owner, origin.source());
        OpenApiContext.set(context);
        try {
            GuardrailPolicy policy = policies.findById(record.getOwnerId()).or(() -> policies.findById("GLOBAL")).orElse(null);
            if (policy != null && Boolean.TRUE.equals(policy.getKillSwitch())) {
                throw new WorkflowException(HttpStatus.FORBIDDEN, "该开发者的开放调用已被紧急停用");
            }
            var input = contentGuard.inspectInput(policy, message);
            if (input.isBlocked()) {
                throw new WorkflowException(HttpStatus.UNPROCESSABLE_ENTITY, input.getMessage());
            }
            ChatRequest chat = new ChatRequest();
            chat.setMessage(input.getProcessedText().trim());
            chat.setInputs(new LinkedHashMap<>(inputs));
            chat.setAccount(origin.source());
            chat.setChannel(origin.source());
            WorkflowChatService.Run run = runtime.run(record.getId(), chat, null);
            var output = contentGuard.inspectOutput(policy, run.result().reply());
            if (output.isBlocked()) {
                throw new WorkflowException(HttpStatus.UNPROCESSABLE_ENTITY, "回复没有通过内容安全审核");
            }
            images.addAll(run.result().images());
            if (run.result().figures() != null) {
                run.result().figures().forEach(f -> images.add(f.url()));
            }
            long tokens = run.result().promptTokens() + run.result().completionTokens();
            task.done(output.getProcessedText(), tokens, System.currentTimeMillis() - began);
            usage.record("workflow-task", WorkflowChatService.STANDALONE + record.getId(), run.conversationId(), 200,
                    null, (int) task.getDurationMs(), run.result().promptTokens(), run.result().completionTokens(),
                    run.result().model());
        } catch (RuntimeException e) {
            log.warn("工作流任务失败 {}: {}", task.getId(), e.getMessage());
            task.failed(e instanceof WorkflowException || e instanceof IllegalArgumentException
                    ? e.getMessage() : "执行失败", System.currentTimeMillis() - began);
        } finally {
            OpenApiContext.clear();
        }
        tasks.save(task);
        if (origin.triggerId() != null) {
            triggers.findById(origin.triggerId()).ifPresent(t -> {
                t.fired(task.getStatus());
                triggers.save(t);
            });
        }
        if (origin.notifyUrl() != null) {
            boolean done = WorkflowTask.DONE.equals(task.getStatus());
            String body = done ? task.getReply() : "执行失败：" + task.getError();
            List<String> pictures = done ? List.copyOf(images) : List.of();
            // 上传图片较慢，不占任务线程
            CompletableFuture.runAsync(() -> pusher.push(origin.notifyUrl(), WorkflowChatService.STANDALONE + record.getId(),
                    "【工作流】" + record.getName(), body, pictures));
        }
        return view(task);
    }

    public PageResult<View> list(String workflowId, int page, int size) {
        var result = tasks.findByWorkflowIdOrderByCreatedAtDesc(workflowId,
                PageRequest.of(Math.max(1, page) - 1, Math.max(1, Math.min(50, size))));
        return new PageResult<>(result.getContent().stream().map(this::view).toList(), result.getTotalElements(),
                result.getNumber() + 1, result.getSize());
    }

    public List<View> batchResults(String workflowId, String batchId) {
        return tasks.findByWorkflowIdAndBatchIdOrderByIdAsc(workflowId, batchId).stream()
                .sorted(java.util.Comparator.comparing(WorkflowTask::getCreatedAt)).map(this::view).toList();
    }

    /** 开放接口查结果：只能查自己这把凭证发起的 */
    public View mine(String workflowId, String taskId, String keyId) {
        return tasks.findById(taskId)
                .filter(t -> t.getWorkflowId().equals(workflowId) && keyId.equals(t.getKeyId()))
                .map(this::view).orElse(null);
    }

    public List<View> myBatch(String workflowId, String batchId, String keyId) {
        List<View> out = new ArrayList<>();
        tasks.findByWorkflowIdAndBatchIdOrderByIdAsc(workflowId, batchId).stream()
                .filter(t -> keyId.equals(t.getKeyId()))
                .sorted(java.util.Comparator.comparing(WorkflowTask::getCreatedAt))
                .forEach(t -> out.add(view(t)));
        return out;
    }

    public View view(WorkflowTask t) {
        return new View(t.getId(), t.getSource(), t.getBatchId(), t.getStatus(), t.getMessage(), read(t.getInputs()),
                t.getReply(), t.getError(), t.getTokens(), t.getDurationMs(), t.getCreatedAt());
    }

    private String write(Map<String, Object> inputs) {
        try {
            return json.writeValueAsString(inputs);
        } catch (JsonProcessingException e) {
            throw new WorkflowException(HttpStatus.BAD_REQUEST, "输入参数格式不对");
        }
    }

    private Map<String, Object> read(String text) {
        if (text == null) {
            return Map.of();
        }
        try {
            return json.readValue(text, new TypeReference<>() {
            });
        } catch (JsonProcessingException e) {
            return Map.of();
        }
    }

    /** 重启后没跑完的记为失败 */
    @EventListener(ApplicationReadyEvent.class)
    public void markInterrupted() {
        tasks.findByStatusIn(List.of(WorkflowTask.QUEUED, WorkflowTask.RUNNING)).forEach(t -> {
            t.failed("服务重启，任务中断", 0);
            tasks.save(t);
        });
    }

    @Scheduled(cron = "0 45 3 * * *")
    public void purge() {
        tasks.deleteBefore(LocalDateTime.now().minusDays(KEEP_DAYS));
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
