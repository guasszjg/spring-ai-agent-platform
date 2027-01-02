package com.shimeta.rag.deep;

/** 一次深度检索的上限 */
public record Limits(int retrievals, int pages, int dataRequests, int modelRequests,
                     long timeoutMs, int maxRecords) {

    public static final Limits STANDARD = new Limits(3, 10, 30, 3, 20_000, 100);
    public static final Limits DEEP = new Limits(5, 20, 60, 4, 40_000, 200);

    /** 站点配置只能调低：每一项都取较小值，并且不超过 DEEP。配置里 0 或负数表示这一项不限 */
    public Limits cappedBy(Limits site) {
        Limits s = site == null ? DEEP : site;
        return new Limits(
                (int) min(retrievals, s.retrievals, DEEP.retrievals),
                (int) min(pages, s.pages, DEEP.pages),
                (int) min(dataRequests, s.dataRequests, DEEP.dataRequests),
                (int) min(modelRequests, s.modelRequests, DEEP.modelRequests),
                min(timeoutMs, s.timeoutMs, DEEP.timeoutMs),
                (int) min(maxRecords, s.maxRecords, DEEP.maxRecords));
    }

    private static long min(long own, long site, long max) {
        return Math.min(Math.min(own, max), site > 0 ? site : max);
    }
}
