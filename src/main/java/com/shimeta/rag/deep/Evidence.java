package com.shimeta.rag.deep;

import java.util.List;
import java.util.Map;

/** 一条可定位的资料：一行结构化条目、一条 FAQ、一个文档片段 */
public record Evidence(String id, SourceRef source, String entityId, String entityName,
                       Map<String, String> fields, String text, boolean truncated,
                       List<String> mediaIds) {
}
