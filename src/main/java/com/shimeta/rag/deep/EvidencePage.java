package com.shimeta.rag.deep;

import java.util.List;

/**
 * @param nextCursor 还有没放下的证据时，下一页从这里取；否则为 null
 * @param totalKnown 总数是否确定。文档片段只取检索的前几条，有片段时总数不确定
 */
public record EvidencePage(List<Evidence> items, String nextCursor, boolean totalKnown, Integer total) {
}
