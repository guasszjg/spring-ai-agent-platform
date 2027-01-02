package com.shimeta.rag.deep;

import java.util.EnumMap;
import java.util.Map;

/** 线程安全计数。先预扣，够了才能发请求 */
public class Budget {

    public enum Kind {
        RETRIEVAL(StopReason.RETRIEVAL_LIMIT), PAGE(StopReason.PAGE_LIMIT),
        DATA_REQUEST(StopReason.REQUEST_LIMIT), MODEL(StopReason.MODEL_LIMIT);

        private final StopReason exhausted;

        Kind(StopReason exhausted) {
            this.exhausted = exhausted;
        }

        public StopReason exhausted() {
            return exhausted;
        }
    }

    private final Map<Kind, Integer> limits = new EnumMap<>(Kind.class);
    private final Map<Kind, Integer> used = new EnumMap<>(Kind.class);
    private StopReason denied;

    public Budget(Limits l) {
        limits.put(Kind.RETRIEVAL, l.retrievals());
        limits.put(Kind.PAGE, l.pages());
        limits.put(Kind.DATA_REQUEST, l.dataRequests());
        limits.put(Kind.MODEL, l.modelRequests());
    }

    /** 不够时一点也不扣，记下原因 */
    public synchronized boolean tryAcquire(Kind kind, int n) {
        if (n < 0) {
            throw new IllegalArgumentException("数量不能为负");
        }
        if (used(kind) + n > limits.get(kind)) {
            denied = kind.exhausted();
            return false;
        }
        used.merge(kind, n, Integer::sum);
        return true;
    }

    public synchronized int used(Kind kind) {
        return used.getOrDefault(kind, 0);
    }

    public synchronized int remaining(Kind kind) {
        return limits.get(kind) - used(kind);
    }

    /** 最近一次被拒的原因，没被拒过为 null */
    public synchronized StopReason denied() {
        return denied;
    }
}
