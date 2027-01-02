package com.shimeta.rag.deep;

import com.shimeta.service.entity.EntityParser;
import com.shimeta.service.entity.EntityQuery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 按取到的顺序收集证据并分页。同一知识库的同一来源只留第一次读到的那个版本；
 * 文字相同但来源不同的各留一条（合并显示由页面做）。
 */
public class EvidenceCollection {

    private final Map<String, Evidence> items = new LinkedHashMap<>();
    private boolean totalKnown = true;

    public void add(SourceRef source, String entityId, String entityName, Map<String, String> fields,
                    String text, List<String> mediaIds) {
        if (text == null || text.isBlank()) {
            return;
        }
        String key = source.kbId() + "|" + source.kind() + "|" + source.sourceId();
        items.putIfAbsent(key, new Evidence(null, source, entityId, entityName,
                fields == null ? Map.of() : fields, text.strip(), false,
                mediaIds == null ? List.of() : mediaIds));
    }

    /**
     * 一个文档片段。里面有多条「【名称】字段：值；」时拆开，各自带名称；记录以外的文字另算一条。
     *
     * @param entityIds 名称归一化后的键（{@link EntityParser#nameKey}）→ 条目 ID
     */
    public void addChunk(SourceRef source, String text, Map<String, String> entityIds, List<String> mediaIds) {
        totalKnown = false;
        List<EntityParser.Segment> segments = EntityParser.segments(text);
        if (segments.stream().filter(s -> s.record() != null).count() < 2) {
            add(source, null, null, null, text, mediaIds);
            return;
        }
        StringBuilder rest = new StringBuilder();
        int n = 0;
        for (EntityParser.Segment s : segments) {
            EntityParser.Record r = s.record();
            if (r == null) {
                rest.append(s.text()).append('\n');
                continue;
            }
            SourceRef part = new SourceRef(source.kbId(), source.kind(), source.sourceId() + "#" + (++n),
                    source.revision(), source.locator(), source.documentId());
            // 整段的图片分不清属于哪一家，拆开后不带
            add(part, entityIds.get(EntityParser.nameKey(r.name())), r.name(), r.fields(), s.text(), List.of());
        }
        add(source, null, null, null, rest.toString(), mediaIds);
    }

    public EvidencePage page(String cursor, int maxTokens) {
        List<Evidence> all = new ArrayList<>(items.values());
        int from = offset(cursor);
        List<Evidence> out = new ArrayList<>();
        int used = 0;
        int i = from;
        for (; i < all.size(); i++) {
            Evidence e = all.get(i);
            String text = e.text();
            boolean cut = false;
            int tokens = EntityQuery.tokensForChars(text.length());
            if (used + tokens > maxTokens) {
                if (!out.isEmpty()) {
                    break;
                }
                // 第一条就超了：截短，否则翻页永远过不去
                int chars = Math.max(1, Math.min(text.length(), EntityQuery.charsForTokens(maxTokens)));
                cut = chars < text.length();
                text = text.substring(0, chars);
                tokens = maxTokens;
            }
            used += tokens;
            out.add(new Evidence("e" + (i + 1), e.source(), e.entityId(), e.entityName(), e.fields(), text, cut,
                    e.mediaIds()));
        }
        String next = i < all.size() ? String.valueOf(i) : null;
        return new EvidencePage(out, next, totalKnown, totalKnown ? all.size() : null);
    }

    private static int offset(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(cursor.trim()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("翻页位置无效");
        }
    }
}
