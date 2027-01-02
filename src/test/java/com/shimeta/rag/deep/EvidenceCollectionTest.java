package com.shimeta.rag.deep;

import com.shimeta.service.entity.EntityParser;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EvidenceCollectionTest {

    private static SourceRef chunk(String id) {
        return new SourceRef("kb1", SourceRef.CHUNK, id, "v1", "商户目录.md");
    }

    @Test
    void mixedChunkSplitsIntoOneEvidencePerShop() {
        EvidenceCollection c = new EvidenceCollection();
        c.addChunk(chunk("c1"), """
                商户目录（节选）
                【甲面馆】分类：餐饮；位置：3楼
                【乙眼镜】分类：眼镜；位置：2楼
                【丙书店】分类：图书；位置：4楼
                """, Map.of(EntityParser.nameKey("乙眼镜"), "ent-2"), List.of("img1"));

        List<Evidence> items = c.page(null, 3000).items();

        assertEquals(4, items.size());
        assertEquals(List.of("甲面馆", "乙眼镜", "丙书店"),
                items.subList(0, 3).stream().map(Evidence::entityName).toList());
        assertEquals("2楼", items.get(1).fields().get("位置"));
        assertEquals("ent-2", items.get(1).entityId());
        assertFalse(items.get(1).text().contains("甲面馆"));
        assertTrue(items.get(0).mediaIds().isEmpty());
        // 记录以外的文字不能丢
        assertNull(items.get(3).entityName());
        assertTrue(items.get(3).text().contains("节选"));
    }

    @Test
    void plainChunkStaysWhole() {
        EvidenceCollection c = new EvidenceCollection();
        c.addChunk(chunk("c1"), "【应用设置】注意：先断电；备注：无", Map.of(), List.of());

        List<Evidence> items = c.page(null, 3000).items();

        assertEquals(1, items.size());
        assertNull(items.get(0).entityName());
    }

    @Test
    void sameSourceKeptOnceWithFirstRevisionButSameTextFromOtherSourceKept() {
        EvidenceCollection c = new EvidenceCollection();
        c.addChunk(chunk("c1"), "营业到 22 点", Map.of(), List.of());
        c.addChunk(new SourceRef("kb1", SourceRef.CHUNK, "c1", "v2", null), "营业到 23 点", Map.of(), List.of());
        c.addChunk(chunk("c2"), "营业到 22 点", Map.of(), List.of());

        List<Evidence> items = c.page(null, 3000).items();

        assertEquals(2, items.size());
        assertEquals("v1", items.get(0).source().revision());
        assertEquals("营业到 22 点", items.get(0).text());
    }

    @Test
    void pagesByTokenBudget() {
        EvidenceCollection c = new EvidenceCollection();
        for (int i = 0; i < 3; i++) {
            c.add(new SourceRef("kb1", SourceRef.ENTITY, "e" + i, "v1", null), "e" + i, "店" + i, Map.of(),
                    "很长的介绍".repeat(20), List.of());
        }

        EvidencePage first = c.page(null, 150);
        EvidencePage second = c.page(first.nextCursor(), 150);

        assertTrue(first.totalKnown());
        assertEquals(3, first.total());
        assertNotNull(first.nextCursor());
        assertEquals("e" + (first.items().size() + 1), second.items().get(0).id());
        assertThrows(IllegalArgumentException.class, () -> c.page("x", 150));
    }

    @Test
    void oversizedFirstItemIsCut() {
        EvidenceCollection c = new EvidenceCollection();
        c.addChunk(chunk("c1"), "字".repeat(5000), Map.of(), List.of());

        EvidencePage page = c.page(null, 100);

        assertTrue(page.items().get(0).truncated());
        assertNull(page.nextCursor());
        assertFalse(page.totalKnown());
        assertNull(page.total());
    }
}
