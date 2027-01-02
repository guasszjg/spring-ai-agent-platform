package com.shimeta.rag.deep;

import com.shimeta.security.CurrentActor;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 一次深度检索的上下文。有效知识库由入口按权限算好后传进来，之后不可改。
 */
public final class RunContext {

    private final String runId = UUID.randomUUID().toString();
    private final CurrentActor actor;
    private final List<String> knowledgeBaseIds;
    private final Limits limits;
    private final long deadline;
    private final BooleanSupplier cancelled;
    private final Budget budget;

    public RunContext(CurrentActor actor, List<String> knowledgeBaseIds, Limits limits, BooleanSupplier cancelled) {
        this.actor = actor;
        this.knowledgeBaseIds = List.copyOf(knowledgeBaseIds);
        this.limits = limits;
        this.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(limits.timeoutMs());
        this.cancelled = cancelled == null ? () -> false : cancelled;
        this.budget = new Budget(limits);
    }

    /** 取消或超时；还能继续时返回 null。发请求前和拿到结果后都要查 */
    public StopReason halted() {
        if (cancelled.getAsBoolean()) {
            return StopReason.CANCELLED;
        }
        return System.nanoTime() - deadline >= 0 ? StopReason.TIMEOUT : null;
    }

    public String runId() {
        return runId;
    }

    public CurrentActor actor() {
        return actor;
    }

    public List<String> knowledgeBaseIds() {
        return knowledgeBaseIds;
    }

    public Limits limits() {
        return limits;
    }

    public Budget budget() {
        return budget;
    }
}
