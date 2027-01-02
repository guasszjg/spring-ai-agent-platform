package com.shimeta.rag.deep;

/**
 * 证据出处。
 *
 * @param kind     ENTITY（结构化条目）/ FAQ / CHUNK（文档片段）
 * @param revision   知识库索引版本；没有版本号时用更新时间
 * @param documentId 所在的文档或 FAQ 的 ID，用来找来源设置；不知道时为 null
 */
public record SourceRef(String kbId, String kind, String sourceId, String revision, String locator,
                        String documentId) {
    public static final String ENTITY = "ENTITY";
    public static final String FAQ = "FAQ";
    public static final String CHUNK = "CHUNK";

    public SourceRef(String kbId, String kind, String sourceId, String revision, String locator) {
        this(kbId, kind, sourceId, revision, locator, null);
    }
}
