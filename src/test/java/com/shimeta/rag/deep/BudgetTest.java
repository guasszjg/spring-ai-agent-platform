package com.shimeta.rag.deep;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BudgetTest {

    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicBoolean cancelled = new AtomicBoolean();

    private static EvidencePage page(int items) {
        Evidence e = new Evidence("e", new SourceRef("kb1", SourceRef.CHUNK, "c", "v", null), null, null,
                Map.of(), "x", false, List.of());
        return new EvidencePage(java.util.Collections.nCopies(items, e), "next", false, null);
    }

    private RunContext context(Limits limits) {
        return new RunContext(null, List.of("kb1"), limits, cancelled::get);
    }

    private BudgetedSource source(RunContext ctx) {
        return new BudgetedSource(ctx, (q, extra) -> {
            requests.incrementAndGet();
            return page(1);
        });
    }

    @Test
    void tenQueriesRunOnlyThreeTimes() {
        BudgetedSource s = source(context(Limits.STANDARD));
        StopReason last = null;
        for (int i = 0; i < 10; i++) {
            last = s.fetch(new QuerySpec("问题" + i)).stop();
        }
        assertEquals(3, requests.get());
        assertEquals(StopReason.RETRIEVAL_LIMIT, last);
    }

    @Test
    void fivePagesCountAsOneRetrievalAndEleventhIsRefused() {
        RunContext ctx = context(Limits.STANDARD);
        BudgetedSource s = source(ctx);
        s.fetch(new QuerySpec("全部门店"));
        for (int i = 1; i < 5; i++) {
            s.fetch(new QuerySpec("全部门店", String.valueOf(i)));
        }
        assertEquals(1, ctx.budget().used(Budget.Kind.RETRIEVAL));
        for (int i = 5; i < 10; i++) {
            assertNull(s.fetch(new QuerySpec("全部门店", String.valueOf(i))).stop());
        }
        assertEquals(StopReason.PAGE_LIMIT, s.fetch(new QuerySpec("全部门店", "10")).stop());
        assertEquals(10, requests.get());
    }

    @Test
    void cursorOnAnUnseenQueryStillCountsAsRetrieval() {
        RunContext ctx = context(Limits.STANDARD);
        source(ctx).fetch(new QuerySpec("新问题", "3"));
        assertEquals(1, ctx.budget().used(Budget.Kind.RETRIEVAL));
    }

    @Test
    void noRequestAfterCancelAndLateResultIsDropped() {
        BudgetedSource s = new BudgetedSource(context(Limits.STANDARD), (q, extra) -> {
            requests.incrementAndGet();
            cancelled.set(true);
            return page(1);
        });
        BudgetedSource.Fetch late = s.fetch(new QuerySpec("a"));
        assertNull(late.page());
        assertEquals(StopReason.CANCELLED, late.stop());
        assertEquals(StopReason.CANCELLED, s.fetch(new QuerySpec("b")).stop());
        assertEquals(1, requests.get());
    }

    @Test
    void timeoutStopsBeforeRequesting() {
        BudgetedSource s = source(context(new Limits(3, 10, 30, 3, 0, 100)));
        assertEquals(StopReason.TIMEOUT, s.fetch(new QuerySpec("a")).stop());
        assertEquals(0, requests.get());
    }

    @Test
    void retriesOnceAndCountsBothRequests() {
        RunContext ctx = context(Limits.STANDARD);
        BudgetedSource s = new BudgetedSource(ctx, (q, extra) -> {
            requests.incrementAndGet();
            throw new IllegalStateException("down");
        });
        assertEquals(StopReason.SOURCE_FAILURE, s.fetch(new QuerySpec("a")).stop());
        assertEquals(2, requests.get());
        assertEquals(2, ctx.budget().used(Budget.Kind.DATA_REQUEST));
        assertEquals(1, ctx.budget().used(Budget.Kind.RETRIEVAL));
    }

    @Test
    void extraRequestIsRefusedWhenOutOfRequests() {
        AtomicBoolean allowed = new AtomicBoolean(true);
        new BudgetedSource(context(new Limits(3, 10, 1, 3, 20_000, 100)), (q, extra) -> {
            allowed.set(extra.getAsBoolean());
            return page(1);
        }).fetch(new QuerySpec("a"));
        assertFalse(allowed.get());
    }

    @Test
    void recordLimitCutsThePage() {
        BudgetedSource s = new BudgetedSource(context(new Limits(3, 10, 30, 3, 20_000, 2)), (q, extra) -> page(5));
        EvidencePage first = s.fetch(new QuerySpec("a")).page();
        assertEquals(2, first.items().size());
        assertNull(first.nextCursor());
        assertEquals(StopReason.PAGE_LIMIT, s.fetch(new QuerySpec("a", "2")).stop());
    }

    @Test
    void siteConfigCanOnlyLower() {
        Limits capped = Limits.DEEP.cappedBy(new Limits(2, 999, 0, 1, 5_000, 0));
        assertEquals(new Limits(2, 20, 60, 1, 5_000, 200), capped);
    }

    @Test
    void autoProfileNeedsPassedProbeAndBigWindow() {
        String ok = "{\"items\":[{\"ok\":true},{\"ok\":true}]}";
        assertEquals(Profile.DEEP, Profile.AUTO.resolve(ok, false, 32768).profile());
        assertEquals(Profile.STANDARD, Profile.AUTO.resolve(ok, false, 8192).profile());
        assertEquals(Profile.STANDARD, Profile.AUTO.resolve(ok, true, 65536).profile());
        assertEquals(Profile.STANDARD, Profile.AUTO.resolve("{\"items\":[{\"ok\":false}]}", false, 65536).profile());
        assertNotNull(Profile.AUTO.resolve(null, false, 65536).note());
    }
}
