package com.shimeta.rag.pipeline;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * 本地文档解析与智能切片器 (Document Splitter & Chunker)
 * 采用层级标点与换行分块算法，支持普通递归切片与高级父子分块 (Parent-Child Chunking)
 */
@Component
public class DocumentChunker {

    public static final int DEFAULT_CHUNK_SIZE = 500;
    public static final int DEFAULT_CHUNK_OVERLAP = 80;

    public static final int DEFAULT_PARENT_CHUNK_SIZE = 1200;
    public static final int DEFAULT_PARENT_CHUNK_OVERLAP = 150;
    public static final int DEFAULT_CHILD_CHUNK_SIZE = 350;
    public static final int DEFAULT_CHILD_CHUNK_OVERLAP = 60;

    private static final List<String> SEPARATORS = Arrays.asList(
            "\n\n",
            "\n",
            "。\n",
            "！\n",
            "？\n",
            "。",
            "！",
            "？",
            "；",
            ";",
            ". ",
            " ",
            ""
    );

    public record ChunkPiece(
            int index,
            String content,
            int charCount,
            long tokenCount
    ) {}

    public record ParentChildPiece(
            int index,
            String childContent,
            String parentChunkId,
            String parentContent,
            int charCount,
            long tokenCount,
            String chunkType
    ) {}

    /**
     * 将长文本切分为有序分段列表（单层分块）
     */
    public List<ChunkPiece> splitText(String text, int chunkSize, int chunkOverlap) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        int targetSize = chunkSize > 0 ? chunkSize : DEFAULT_CHUNK_SIZE;
        int overlap = (chunkOverlap >= 0 && chunkOverlap < targetSize) ? chunkOverlap : DEFAULT_CHUNK_OVERLAP;

        String normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim();
        List<String> rawChunks = recursiveSplit(normalized, targetSize, overlap, 0);

        List<ChunkPiece> results = new ArrayList<>();
        int index = 0;
        for (String raw : rawChunks) {
            String trimmed = raw.trim();
            if (!trimmed.isEmpty()) {
                long tokens = estimateTokens(trimmed);
                results.add(new ChunkPiece(index++, trimmed, trimmed.length(), tokens));
            }
        }
        return results;
    }

    public List<ChunkPiece> splitText(String text) {
        return splitText(text, DEFAULT_CHUNK_SIZE, DEFAULT_CHUNK_OVERLAP);
    }

    /**
     * 高级父子切片管线 (Parent-Child Chunking)
     * 父块 (1200~1500字符) 保持段落大上下文；子块 (300~400字符) 用于高精度向量召回
     */
    public List<ParentChildPiece> splitParentChild(String text) {
        return split(text, ChunkSettings.defaults());
    }

    /**
     * 按分块设置切片：父子分块与默认流程相同，只是大小可调；
     * 普通分块按章节装块（同父块的装法），每块自成一块，不再细分
     */
    public List<ParentChildPiece> split(String text, ChunkSettings settings) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        ChunkSettings s = settings != null ? settings : ChunkSettings.defaults();
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim();

        // 短文本直接作为单一切片，无需二级切割
        if (normalized.length() <= s.splitThreshold()) {
            long tokens = estimateTokens(normalized);
            return List.of(new ParentChildPiece(
                    0,
                    normalized,
                    null,
                    normalized,
                    normalized.length(),
                    tokens,
                    "STANDALONE"
            ));
        }

        // 1. 先切割父块大段落：按章节标题分节，整节装进父块，一节放不下才在节内按长度切。
        //    只按长度切时，一个分类的表头会和上一个分类的最后几条落进同一个父块，下一条却被切到别的父块
        List<ParentChildPiece> pieces = new ArrayList<>();
        int globalIndex = 0;
        if (s.flat()) {
            for (String raw : packSections(splitSections(normalized), s.childSize(), s.childOverlap())) {
                String content = raw.trim();
                if (content.isEmpty()) continue;
                pieces.add(new ParentChildPiece(globalIndex++, content, null, content, content.length(),
                        estimateTokens(content), "STANDALONE"));
            }
            return pieces;
        }
        List<String> parentRawList = packSections(splitSections(normalized), s.parentSize(), s.parentOverlap());

        for (String parentRaw : parentRawList) {
            String parentContent = parentRaw.trim();
            if (parentContent.isEmpty()) continue;

            String parentChunkId = "parent_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);

            // 2. 将父块进一步细切为子块
            List<String> childRawList = recursiveSplit(parentContent, s.childSize(), s.childOverlap(), 0);
            for (String childRaw : childRawList) {
                String childContent = childRaw.trim();
                if (childContent.isEmpty()) continue;

                long tokens = estimateTokens(childContent);
                pieces.add(new ParentChildPiece(
                        globalIndex++,
                        childContent,
                        parentChunkId,
                        parentContent,
                        childContent.length(),
                        tokens,
                        "CHILD"
                ));
            }
        }

        return pieces;
    }

    /**
     * 按 Markdown 标题行（PDF、Word 的章节标题在解析时已标成 Markdown 标题）把原文分成若干节，
     * 每节从标题行开始；代码块里以 # 开头的行不算标题。拼起来与原文一致；没有标题时整篇是一节
     */
    static List<String> splitSections(String text) {
        List<String> sections = new ArrayList<>();
        boolean inFence = false;
        int sectionStart = 0;
        int offset = 0;
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("```")) {
                inFence = !inFence;
            } else if (!inFence && offset > sectionStart && MD_HEADING.matcher(trimmed).matches()) {
                sections.add(text.substring(sectionStart, offset));
                sectionStart = offset;
            }
            offset += line.length() + 1;
        }
        sections.add(text.substring(sectionStart));
        // 只有标题、没有正文的节（如「# 2 商场知识」后面紧跟「## 2.1 停车场」）并进下一节，
        // 否则它可能单独成为一个只有标题的父块，或者挂在上一个父块的末尾
        List<String> merged = new ArrayList<>();
        StringBuilder pending = new StringBuilder();
        for (String section : sections) {
            pending.append(section);
            if (!headingsOnly(section)) {
                merged.add(pending.toString());
                pending.setLength(0);
            }
        }
        if (!pending.isEmpty()) {
            merged.add(pending.toString());
        }
        return merged;
    }

    private static boolean headingsOnly(String section) {
        for (String line : section.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !MD_HEADING.matcher(trimmed).matches()) {
                return false;
            }
        }
        return true;
    }

    /**
     * 把相邻的整节依次装进父块：装得下就和前面的节放在一起，装不下就另起一个父块；
     * 一节本身超过父块大小时，这一节单独按长度切。父块不会从一节的中间开始
     */
    private List<String> packSections(List<String> sections, int targetSize, int overlap) {
        List<String> parents = new ArrayList<>();
        // 按原文拼接（保留节之间原有的换行），切片内容才能在原文里定位到，用于计算上下文标题
        StringBuilder current = new StringBuilder();
        // 当前父块里最后一节的起点：这一节很短（如「# 二、商场知识库 共 49 条」）时，跟着下一节走
        int lastStart = 0;
        for (String section : sections) {
            String trimmed = section.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.length() > targetSize) {
                String lastPart = current.substring(lastStart);
                if (!lastPart.isBlank() && lastPart.strip().length() <= SHORT_PIECE) {
                    trimmed = (lastPart + section).strip();
                    current.setLength(lastStart);
                }
                flush(parents, current);
                lastStart = 0;
                List<String> pieces = recursiveSplit(trimmed, targetSize, overlap, 0);
                // 没有标题的文档（只有一节）保持原来的切法
                parents.addAll(sections.size() > 1 ? mergeShortTail(pieces, targetSize) : pieces);
                continue;
            }
            if (current.toString().strip().length() + 1 + trimmed.length() > targetSize) {
                String lastPart = current.substring(lastStart);
                boolean carry = !lastPart.isBlank() && lastPart.strip().length() <= SHORT_PIECE
                        && lastPart.strip().length() + 1 + trimmed.length() <= targetSize + SHORT_PIECE;
                current.setLength(carry ? lastStart : current.length());
                flush(parents, current);
                current.append(carry ? lastPart : "");
            }
            lastStart = current.length();
            current.append(section);
        }
        flush(parents, current);
        return parents;
    }

    /** 短于这个长度的一段不单独成为父块：节前的短引导并进这一节，节尾切剩的一小截并回前一块 */
    static final int SHORT_PIECE = 150;

    /**
     * 一节按长度切完后，切出来的一小截（常是一条记录被换页或换行截断的结尾）并回前一块，
     * 前一块最多因此超出 {@value #SHORT_PIECE} 字
     */
    private static List<String> mergeShortTail(List<String> pieces, int targetSize) {
        List<String> merged = new ArrayList<>();
        for (String piece : pieces) {
            String trimmed = piece.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            int last = merged.size() - 1;
            if (last >= 0 && trimmed.length() <= SHORT_PIECE
                    && merged.get(last).length() + 1 + trimmed.length() <= targetSize + SHORT_PIECE) {
                merged.set(last, merged.get(last) + "\n" + trimmed);
            } else {
                merged.add(piece);
            }
        }
        // 一节开头就是一小截（如标题和「共 49 条」后面紧跟换页）时，并到后一块的前面
        if (merged.size() > 1 && merged.get(0).strip().length() <= SHORT_PIECE
                && merged.get(0).length() + 1 + merged.get(1).length() <= targetSize + SHORT_PIECE) {
            merged.set(1, merged.get(0) + "\n" + merged.get(1));
            merged.remove(0);
        }
        return merged;
    }

    private static void flush(List<String> parents, StringBuilder current) {
        String parent = current.toString().strip();
        if (!parent.isEmpty()) {
            parents.add(parent);
        }
        current.setLength(0);
    }

    /** 上下文标题最多带几级章节（只取最深的几级） */
    static final int MAX_TITLE_LEVELS = 3;
    static final int MAX_TITLE_CHARS = 200;
    private static final java.util.regex.Pattern MD_HEADING = java.util.regex.Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");
    private static final java.util.regex.Pattern HEADING_NUMBER = java.util.regex.Pattern.compile("^\\d{1,2}(?:\\.\\d{1,3}){0,5}\\s+");

    private record Heading(int offset, int level, String title) {}

    /**
     * 每个切片的上下文标题：「文档名 › 章 › 节」。按切片在原文里的位置，取它所在的 Markdown 标题路径
     * （PDF、Word 的章节标题在解析时已标成 Markdown 标题）。切片的切分方式不变，标题只用于检索。
     *
     * @param text          切片用的原文（和 {@link #splitParentChild} 收到的一样）
     * @param documentTitle 文档名（不含扩展名），为空时只用章节路径
     * @return 和 pieces 一一对应；没有任何标题信息时对应位置为 null
     */
    public List<String> contextTitles(String text, List<ParentChildPiece> pieces, String documentTitle) {
        List<String> titles = new ArrayList<>(pieces.size());
        if (text == null || text.isBlank()) {
            pieces.forEach(p -> titles.add(buildTitle(documentTitle, List.of())));
            return titles;
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim();
        List<Heading> headings = findHeadings(normalized);
        int cursor = 0;
        for (ParentChildPiece piece : pieces) {
            int offset = locate(normalized, piece.childContent(), cursor);
            if (offset >= 0) {
                cursor = offset;
            }
            titles.add(buildTitle(documentTitle, headingPath(headings, skipLeadingHeadings(normalized, offset >= 0 ? offset : cursor))));
        }
        return titles;
    }

    /** 切片以标题行开头时（如「# 第一章」「## 1.1 概述」接正文），按正文开始的位置算路径，标题都算进去 */
    private static int skipLeadingHeadings(String text, int offset) {
        int pos = offset;
        while (pos < text.length()) {
            int end = text.indexOf('\n', pos);
            String line = (end < 0 ? text.substring(pos) : text.substring(pos, end)).trim();
            if (!line.isEmpty() && !MD_HEADING.matcher(line).matches()) {
                return pos;
            }
            if (end < 0) {
                return text.length();
            }
            pos = end + 1;
        }
        return pos;
    }

    private static List<Heading> findHeadings(String text) {
        List<Heading> headings = new ArrayList<>();
        boolean inFence = false;
        int offset = 0;
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("```")) {
                inFence = !inFence;
            } else if (!inFence) {
                java.util.regex.Matcher m = MD_HEADING.matcher(trimmed);
                if (m.matches()) {
                    String title = HEADING_NUMBER.matcher(m.group(2).trim()).replaceFirst("").trim();
                    if (!title.isEmpty()) {
                        headings.add(new Heading(offset, m.group(1).length(), title));
                    }
                }
            }
            offset += line.length() + 1;
        }
        return headings;
    }

    /** 切片正文在原文里的位置：先从上一个切片之后找，找不到再从头找；用开头一段文字定位 */
    private static int locate(String text, String content, int from) {
        if (content == null || content.isBlank()) {
            return -1;
        }
        String probe = content.strip();
        probe = probe.substring(0, Math.min(40, probe.length()));
        int idx = text.indexOf(probe, Math.max(0, from));
        return idx >= 0 ? idx : text.indexOf(probe);
    }

    private static List<String> headingPath(List<Heading> headings, int offset) {
        List<Heading> stack = new ArrayList<>();
        for (Heading h : headings) {
            if (h.offset() > offset) {
                break;
            }
            while (!stack.isEmpty() && stack.get(stack.size() - 1).level() >= h.level()) {
                stack.remove(stack.size() - 1);
            }
            stack.add(h);
        }
        List<String> path = new ArrayList<>();
        for (int i = Math.max(0, stack.size() - MAX_TITLE_LEVELS); i < stack.size(); i++) {
            path.add(stack.get(i).title());
        }
        return path;
    }

    static String buildTitle(String documentTitle, List<String> path) {
        List<String> parts = new ArrayList<>();
        if (documentTitle != null && !documentTitle.isBlank()) {
            parts.add(documentTitle.trim());
        }
        parts.addAll(path);
        if (parts.isEmpty()) {
            return null;
        }
        String title = String.join(" › ", parts);
        return title.length() > MAX_TITLE_CHARS ? title.substring(0, MAX_TITLE_CHARS) : title;
    }

    /** 文件名去掉路径和扩展名，作为上下文标题里的文档名 */
    public static String documentTitle(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return null;
        }
        String name = fileName.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /** 向量化和关键词检索用的文本：上下文标题 + 正文；回答时引用的仍是正文 */
    public static String indexText(String contextTitle, String content) {
        if (contextTitle == null || contextTitle.isBlank()) {
            return content;
        }
        return contextTitle + "\n" + (content == null ? "" : content);
    }

    private List<String> recursiveSplit(String text, int targetSize, int overlap, int sepIndex) {
        List<String> chunks = new ArrayList<>();
        if (text.length() <= targetSize) {
            chunks.add(text);
            return chunks;
        }

        if (sepIndex >= SEPARATORS.size() - 1) {
            // 兜底：按字符强制截断
            for (int i = 0; i < text.length(); i += (targetSize - overlap)) {
                int end = Math.min(text.length(), i + targetSize);
                chunks.add(text.substring(i, end));
                if (end == text.length()) break;
            }
            return chunks;
        }

        String separator = SEPARATORS.get(sepIndex);
        String[] parts = separator.isEmpty() ? new String[]{text} : text.split(java.util.regex.Pattern.quote(separator));

        StringBuilder current = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;

            if (current.length() + part.length() + separator.length() <= targetSize) {
                if (!current.isEmpty() && !separator.isEmpty()) {
                    current.append(separator);
                }
                current.append(part);
            } else {
                if (!current.isEmpty()) {
                    chunks.add(current.toString());
                    current.setLength(0);
                }

                if (part.length() > targetSize) {
                    // 该段本身超长，深入下一级细粒度分隔符切割
                    chunks.addAll(recursiveSplit(part, targetSize, overlap, sepIndex + 1));
                } else {
                    current.append(part);
                }
            }
        }

        if (!current.isEmpty()) {
            chunks.add(current.toString());
        }

        return chunks;
    }

    /**
     * 估算 Token 数量 (中文字符约 1.5 token，英文单词约 1.3 token)
     */
    public long estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0L;
        }
        int chineseCount = 0;
        int otherCount = 0;
        for (char c : text.toCharArray()) {
            if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                chineseCount++;
            } else {
                otherCount++;
            }
        }
        // 按模型返回的真实用量校准：中文正文约 0.7 Token/字（含标点和英文），汉字按 0.9 算时总量接近真实值。
        // 原来按 1.5 算，比真实值高约 1.6 倍，上下文预算会提前用完，排在后面的资料被丢掉
        return Math.max(1L, Math.round(chineseCount * 0.9 + (otherCount / 4.0) * 1.2));
    }
}
