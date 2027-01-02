package com.shimeta.rag.deep;

/**
 * 证据出处。
 *
 * @param kind     ENTITY（结构化条目）/ FAQ / CHUNK（文档片段）
 * @param revision 知识库索引版本；没有版本号时用更新时间
 */
public record SourceRef(String kbId, String kind, String sourceId, String revision, String locator) {
    public static final String ENTITY = "ENTITY";
    public static final String FAQ = "FAQ";
    public static final String CHUNK = "CHUNK";
}
