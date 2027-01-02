package com.shimeta.rag.deep;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * 深度检索取证据的唯一入口：发请求前查取消、超时、预算，回来后丢弃迟到的结果。
 * 一个 {@link RunContext} 用一个实例，在请求线程里串行调用。
 */
public class BudgetedSource {

    private static final Logger log = LoggerFactory.getLogger(BudgetedSource.class);

    /** 实际的数据源 */
    public interface Source {
        /**
         * @param extraRequest 需要多发一次底层请求时先问它；返回 false 就不能发
         */
        EvidencePage fetch(QuerySpec query, BooleanSupplier extraRequest);
    }

    /** page 为 null 表示没取到，stop 说明原因；取到时 stop 为 null */
    public record Fetch(EvidencePage page, StopReason stop) {
    }

    private final RunContext ctx;
    private final Source source;
    private final Set<String> retrieved = new HashSet<>();
    private int records;

    public BudgetedSource(RunContext ctx, Source source) {
        this.ctx = ctx;
        this.source = source;
    }

    public Fetch fetch(QuerySpec query) {
        StopReason halted = ctx.halted();
        if (halted != null) {
            return stopped(halted);
        }
        if (records >= ctx.limits().maxRecords()) {
            return stopped(StopReason.PAGE_LIMIT);
        }
        // 没查过的问题算一次检索，带着游标也一样；同一问题翻页只算页数
        boolean newQuery = query.cursor() == null || !retrieved.contains(query.query());
        Budget budget = ctx.budget();
        int requests = Math.max(1, ctx.knowledgeBaseIds().size());
        // 先看够不够再扣，免得被拒时白扣
        if (newQuery && budget.remaining(Budget.Kind.RETRIEVAL) < 1) {
            budget.tryAcquire(Budget.Kind.RETRIEVAL, 1);
            return stopped(StopReason.RETRIEVAL_LIMIT);
        }
        if (budget.remaining(Budget.Kind.PAGE) < 1) {
            budget.tryAcquire(Budget.Kind.PAGE, 1);
            return stopped(StopReason.PAGE_LIMIT);
        }
        if (!budget.tryAcquire(Budget.Kind.DATA_REQUEST, requests)) {
            return stopped(StopReason.REQUEST_LIMIT);
        }
        budget.tryAcquire(Budget.Kind.PAGE, 1);
        if (newQuery) {
            budget.tryAcquire(Budget.Kind.RETRIEVAL, 1);
            retrieved.add(query.query());
        }
        for (int attempt = 1; ; attempt++) {
            try {
                EvidencePage page = source.fetch(query,
                        () -> ctx.halted() == null && budget.tryAcquire(Budget.Kind.DATA_REQUEST, 1));
                StopReason late = ctx.halted();
                return late != null ? stopped(late) : new Fetch(withinRecords(page), null);
            } catch (RuntimeException e) {
                log.warn("深度检索取证据失败（第 {} 次）: {}", attempt, e.getMessage());
                StopReason now = ctx.halted();
                if (now != null) {
                    return stopped(now);
                }
                if (attempt >= 2 || !budget.tryAcquire(Budget.Kind.DATA_REQUEST, requests)) {
                    return stopped(StopReason.SOURCE_FAILURE);
                }
            }
        }
    }

    private EvidencePage withinRecords(EvidencePage page) {
        int room = ctx.limits().maxRecords() - records;
        if (page.items().size() <= room) {
            records += page.items().size();
            return page;
        }
        records += room;
        List<Evidence> kept = List.copyOf(page.items().subList(0, room));
        // 条数到顶就不再翻页，也不能算查全
        return new EvidencePage(kept, null, false, null);
    }

    private static Fetch stopped(StopReason reason) {
        return new Fetch(null, reason);
    }
}
