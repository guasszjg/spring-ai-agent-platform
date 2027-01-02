package com.shimeta.rag.deep;

/** 一次取证据的请求。步骤 05 的问题分析会在这里加条件 */
public record QuerySpec(String query, String cursor) {
    public QuerySpec(String query) {
        this(query, null);
    }
}
