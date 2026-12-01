package com.shimeta.rag.pipeline;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class DocumentChunkerSectionTest {

    private final DocumentChunker chunker = new DocumentChunker();

    private static String records(String category, String prefix, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= count; i++) {
            sb.append("【").append(prefix).append(i).append("】分类：").append(category)
                    .append("；位置：A区L3；主营范围：").append("内容".repeat(60)).append("。\n");
        }
        return sb.toString();
    }

    private static Set<String> parents(List<DocumentChunker.ParentChildPiece> pieces) {
        Set<String> parents = new LinkedHashSet<>();
        pieces.forEach(p -> parents.add(p.parentContent()));
        return parents;
    }

    @Test
    void aSectionThatFitsIsNeverSplitAcrossParents() {
        // 只按长度切时，第一个父块会装进「书店」整节加上「休闲娱乐」的表头和前两条，第三条被切到下一个父块
        String text = "## 1.1 商户-书店\n" + records("商户-书店", "书店", 5)
                + "## 1.2 商户-休闲娱乐\n商户-休闲娱乐共 3 家：影城、美术馆、大美术馆。\n" + records("商户-休闲娱乐", "娱乐", 3);
        List<DocumentChunker.ParentChildPiece> pieces = chunker.splitParentChild(text);

        List<String> leisureParents = parents(pieces).stream().filter(p -> p.contains("商户-休闲娱乐")).toList();
        assertThat(leisureParents).hasSize(1);
        String leisure = leisureParents.get(0);
        assertThat(leisure).startsWith("## 1.2 商户-休闲娱乐").contains("共 3 家", "娱乐1】", "娱乐2】", "娱乐3】");
        assertThat(leisure).doesNotContain("分类：商户-书店");
    }

    @Test
    void smallSectionsArePackedTogetherWhole() {
        String text = "# 1 商户知识\n## 1.1 商户-书店\n" + records("商户-书店", "书店", 1)
                + "## 1.2 商户-母婴\n" + records("商户-母婴", "母婴", 1)
                + "## 1.3 商户-眼镜\n" + records("商户-眼镜", "眼镜", 1);
        Set<String> parents = parents(chunker.splitParentChild(text));
        assertThat(parents).hasSize(1);
        assertThat(parents.iterator().next()).contains("1.1 商户-书店", "1.2 商户-母婴", "1.3 商户-眼镜");
    }

    @Test
    void anOversizedSectionIsSplitInsideAndTheNextSectionStartsFresh() {
        String text = "## 1.1 商户-餐饮\n" + records("商户-餐饮", "餐饮", 20)
                + "## 1.2 商户-书店\n" + records("商户-书店", "书店", 1);
        List<String> parents = List.copyOf(parents(chunker.splitParentChild(text)));
        assertThat(parents.size()).isGreaterThan(2);
        assertThat(parents).noneMatch(DocumentChunkerSectionTest::onlyHeadings);
        assertThat(parents.get(parents.size() - 1)).startsWith("## 1.2 商户-书店");
        assertThat(parents.subList(0, parents.size() - 1)).noneMatch(p -> p.contains("商户-书店"));
    }

    private static boolean onlyHeadings(String parent) {
        return parent.lines().allMatch(l -> l.isBlank() || l.trim().startsWith("#"));
    }

    @Test
    void aHeadingWithoutBodyStaysWithTheNextSection() {
        // 上一类刚好装满一个父块，接着是「# 2 商场知识」和一节放不进剩余空间的内容
        String filler = "## 1.9 商户-餐饮\n" + records("商户-餐饮", "餐饮", 7);
        String oversized = "# 2 商场知识\n## 2.1 商场知识-停车场\n" + records("商场知识-停车场", "停车", 12);
        String fitsAlone = "# 3 智能体话术\n## 3.1 Agent-闲聊兜底\n" + records("Agent-闲聊兜底", "闲聊", 6);
        for (String text : List.of(filler + oversized, filler + fitsAlone)) {
            List<String> parents = List.copyOf(parents(chunker.splitParentChild(text)));
            assertThat(parents).noneMatch(DocumentChunkerSectionTest::onlyHeadings);
            assertThat(parents).anyMatch(p -> p.startsWith("# 2 商场知识\n## 2.1") || p.startsWith("# 3 智能体话术\n## 3.1"));
            assertThat(parents.get(0)).doesNotContain("# 2 商场知识", "# 3 智能体话术");
        }
    }

    @Test
    void shortLeftoversDoNotBecomeTheirOwnParents() {
        // 「# 二、xxx 共 49 条」这样的短引导后面接一节很长的内容；长节切到最后只剩半句
        String text = "## 1.1 商户-书店\n" + records("商户-书店", "书店", 2)
                + "# 二、商场业务知识库\n共 49 条\n## 商场知识-停车场（6 条）\n" + records("商场知识-停车场", "停车", 8) + "最后半句。";
        List<String> parents = List.copyOf(parents(chunker.splitParentChild(text)));
        assertThat(parents).allMatch(p -> p.length() > DocumentChunker.SHORT_PIECE);
        assertThat(parents).anyMatch(p -> p.startsWith("# 二、商场业务知识库\n共 49 条\n## 商场知识-停车场"));
        assertThat(parents.get(parents.size() - 1)).endsWith("最后半句。");
    }

    @Test
    void textWithoutHeadingsIsSplitAsBefore() {
        String text = ("普通段落内容。".repeat(40) + "\n\n").repeat(6);
        assertThat(DocumentChunker.splitSections(text.trim())).hasSize(1);
        assertThat(parents(chunker.splitParentChild(text))).allMatch(p -> p.length() <= DocumentChunker.DEFAULT_PARENT_CHUNK_SIZE);
    }

    @Test
    void hashLinesInsideCodeFencesDoNotStartSections() {
        String text = "# 安装\n```\n# 注释\n```\n说明。";
        assertThat(DocumentChunker.splitSections(text)).hasSize(1);
        assertThat(String.join("", DocumentChunker.splitSections("# A\n正文\n## B\n正文"))).isEqualTo("# A\n正文\n## B\n正文");
    }
}
