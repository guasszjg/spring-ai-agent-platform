package com.shimeta.service.figure;

import com.shimeta.rag.pipeline.ChineseTokenizer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 图片和切片按文字内容关联（不看位置）：
 * <ul>
 *   <li>图注：包含这句图注、或引用了同一图号（「见图 3-2」）的切片都关联；</li>
 *   <li>识别结果：清洗后和本文档每个切片按词打分，第一名够高、并且明显高于第二名才关联。第一、二名同属一个父块或相邻时算同一处。</li>
 * </ul>
 * 宁可不关联，不关联错。
 */
public final class FigureMatcher {

    private FigureMatcher() {
    }

    /** 本文档的一个切片：比对用 上下文标题 + 正文 */
    /** pageIndex / pageEnd：分块开头、结尾在 PDF 的第几页（0 起），Word 或找不到时为空 */
    public record ChunkText(String id, String parentId, int index, String text, Integer pageIndex, Integer pageEnd) {
        public ChunkText(String id, String parentId, int index, String text) {
            this(id, parentId, index, text, null, null);
        }

        public ChunkText(String id, String parentId, int index, String text, Integer pageIndex) {
            this(id, parentId, index, text, pageIndex, pageIndex);
        }

        /** 图片所在页离这个分块的页码范围有几页（在范围内为 0）；不知道页码时为 1000 */
        public int pageDistance(Integer page) {
            if (page == null || pageIndex == null) {
                return 1000;
            }
            int end = pageEnd == null || pageEnd < pageIndex ? pageIndex : pageEnd;
            return page < pageIndex ? pageIndex - page : page > end ? page - end : 0;
        }
    }

    /**
     * 按分块顺序找每个分块开头、结尾在 PDF 的哪一页（0 起）。pageTexts 为每页去空白后的文字。
     * 开头从上一个分块的开头页往后找（避免目录页里的同名标题抢先），找不到再从头找；结尾从开头页往后找。
     * 找不到的为 null。
     */
    public static Integer[][] chunkPageRanges(List<String> pageTexts, List<String> contents) {
        Integer[][] out = new Integer[contents.size()][2];
        int cursor = 0;
        for (int i = 0; i < contents.size(); i++) {
            String body = contents.get(i) == null ? "" : contents.get(i).replaceAll("\\s+", "").replaceAll("^#+", "");
            String head = body.length() > 20 ? body.substring(0, 20) : body;
            if (head.length() < 6) {
                continue;
            }
            Integer start = findPage(pageTexts, head, cursor);
            if (start == null && cursor > 0) {
                start = findPage(pageTexts, head, 0);
            }
            if (start == null) {
                continue;
            }
            cursor = Math.max(cursor, start);
            // 结尾 20 个字可能正好跨页，找不到再用最后 10 个字
            String tail = body.length() > 20 ? body.substring(body.length() - 20) : body;
            Integer end = findPage(pageTexts, tail, start);
            if (end == null && body.length() > 10) {
                end = findPage(pageTexts, body.substring(body.length() - 10), start);
            }
            out[i][0] = start;
            out[i][1] = end == null || end - start > 30 ? start : end;
        }
        return out;
    }

    private static Integer findPage(List<String> pageTexts, String key, int from) {
        for (int pg = Math.max(0, from); pg < pageTexts.size(); pg++) {
            if (pageTexts.get(pg).contains(key)) {
                return pg;
            }
        }
        return null;
    }

    /**
     * 第一名分块就在图片所在页或上一页时（截图一般紧跟在说明文字后面），放宽最低分：位置只作为佐证，
     * 仍要求文字比对第一名明显高于第二名。按两本手册 80 张图核对：关联 30 → 35 张，配错仍是 1 张。
     */
    public static final double NEAR_PAGE_MIN_SCORE = 0.1;

    public record Scored(String chunkId, double score) {
    }

    /** 识别结果比对：linked 为空时 reason 说明原因（NO_TEXT / NO_MATCH） */
    /** bestChunkId：得分最高的分块（没关联时也给出，便于排查和校准阈值） */
    /** top：得分最高的至多 3 处（同一父块或相邻的算一处），没关联时作为建议候选给人选 */
    public record MatchResult(List<Scored> linked, String reason, double best, double second, String bestChunkId, List<Scored> top) {
        public MatchResult(List<Scored> linked, String reason, double best, double second, String bestChunkId) {
            this(linked, reason, best, second, bestChunkId, List.of());
        }

        public boolean matched() {
            return !linked.isEmpty();
        }
    }

    /** 建议候选最多几处、最低分 */
    static final int SUGGEST_MAX = 3;
    static final double SUGGEST_MIN_SCORE = 0.05;

    private static List<Scored> topPlaces(double[] scores, List<ChunkText> chunks) {
        Integer[] order = new Integer[scores.length];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, (a, b) -> Double.compare(scores[b], scores[a]));
        List<Scored> out = new ArrayList<>();
        List<ChunkText> picked = new ArrayList<>();
        for (int i : order) {
            if (out.size() >= SUGGEST_MAX || scores[i] < SUGGEST_MIN_SCORE) {
                break;
            }
            ChunkText c = chunks.get(i);
            if (picked.stream().anyMatch(p -> samePlace(p, c))) {
                continue;
            }
            picked.add(c);
            out.add(new Scored(c.id(), round(scores[i])));
        }
        return out;
    }

    private static final Pattern FIGURE_NO = Pattern.compile(
            "(?:图|Figure|Fig\\.?)\\s*([0-9一二三四五六七八九十]+(?:\\s*[-.．—–_]\\s*[0-9]+)*)", Pattern.CASE_INSENSITIVE);

    /** 图注里的图号，统一成「3-2」的写法；没有图号返回空 */
    public static Optional<String> figureNumber(String caption) {
        if (caption == null) {
            return Optional.empty();
        }
        Matcher m = FIGURE_NO.matcher(caption.strip());
        if (!m.lookingAt()) {
            return Optional.empty();
        }
        return Optional.of(normalizeNo(m.group(1)));
    }

    private static String normalizeNo(String no) {
        return no.replaceAll("\\s+", "").replaceAll("[.．—–_]", "-");
    }

    private static String compact(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    /** 图注关联：切片里出现整句图注，或引用了同一图号 */
    public static List<String> captionMatches(String caption, List<ChunkText> chunks) {
        return captionMatches(caption, chunks, null, true);
    }

    /** 一个分块里提到这么多个不同图号，当作图目录（插图清单），不拿来关联 */
    static final int FIGURE_LIST_MIN_NUMBERS = 4;
    /** 图号引用命中超过这么多段时，只保留离图片近的 */
    static final int MAX_NUMBER_REFS = 3;

    /**
     * 图注关联，带图号核对：
     * <ul>
     *   <li>提到 4 个以上不同图号的分块当作图目录，跳过；</li>
     *   <li>图号在本文档不唯一（每章从「图 1」重新编号）或引用的段太多（超过 3 段）时，图号引用只认离图片 2 页以内的；
     *       不知道图片页码时不认图号引用，只认整句图注。</li>
     * </ul>
     * @param numberUnique 本文档里只有这一张图用这个图号
     */
    public static List<String> captionMatches(String caption, List<ChunkText> chunks, Integer figurePage, boolean numberUnique) {
        List<String> out = new ArrayList<>();
        if (caption == null || caption.isBlank()) {
            return out;
        }
        String cap = compact(caption);
        // PPTX：「【第 N 页】 标题 · 替代文字」只按页标记和标题找本页
        if (caption.startsWith("【第") && caption.contains(com.shimeta.rag.parser.FigureExtractor.PPTX_CAPTION_SEP)) {
            cap = compact(caption.substring(0, caption.indexOf(com.shimeta.rag.parser.FigureExtractor.PPTX_CAPTION_SEP)));
        }
        Optional<String> no = figureNumber(caption);
        List<ChunkText> byNumber = new ArrayList<>();
        for (ChunkText c : chunks) {
            String text = compact(c.text());
            if (text.isEmpty()) {
                continue;
            }
            Set<String> numbers = new HashSet<>();
            boolean numberHit = false;
            Matcher m = FIGURE_NO.matcher(c.text());
            while (m.find()) {
                String n = normalizeNo(m.group(1));
                numbers.add(n);
                numberHit |= no.isPresent() && n.equals(no.get());
            }
            if (numbers.size() >= FIGURE_LIST_MIN_NUMBERS) {
                continue;
            }
            if (cap.length() >= 4 && text.contains(cap)) {
                out.add(c.id());
            } else if (numberHit) {
                byNumber.add(c);
            }
        }
        boolean restrict = !numberUnique || byNumber.size() > MAX_NUMBER_REFS;
        Set<String> keep = new HashSet<>(out);
        for (ChunkText c : byNumber) {
            if (!restrict || figurePage != null && c.pageDistance(figurePage) <= 2) {
                keep.add(c.id());
            }
        }
        // 按分块顺序返回
        return chunks.stream().map(ChunkText::id).filter(keep::contains).toList();
    }

    /** 本文档各图号用了几次（按图注里的图号） */
    public static Map<String, Integer> figureNumberCounts(List<String> captions) {
        Map<String, Integer> out = new HashMap<>();
        for (String c : captions) {
            figureNumber(c).ifPresent(n -> out.merge(n, 1, Integer::sum));
        }
        return out;
    }

    /** 识别结果清洗后少于这么多个不同的词，就不参与比对 */
    static final int MIN_TOKENS = 3;
    /** 在超过这个比例的切片里都出现的词是常见词，不参与比对 */
    static final double COMMON_RATIO = 0.6;

    /**
     * 识别结果比对。text 是图中原样文字（权重 1），description 是模型描述（权重 0.5）。
     *
     * @param minScore 第一名的最低分（命中词的 idf 加权占比，0–1）
     * @param minRatio 第一名至少是第二名的多少倍
     */
    public static MatchResult matchRecognized(String text, String description, List<ChunkText> chunks,
                                              double minScore, double minRatio) {
        return matchRecognized(text, description, chunks, minScore, minRatio, Set.of());
    }

    /**
     * 图中原样文字少于这么多个字（去掉空白和标点）时不关联：单个按钮、提示条（「节目导入成功」）、图标、空白图
     * 字太少，靠描述凑分容易配错
     */
    static final int MIN_TEXT_CHARS = 10;

    /** 同一文档里超过这个比例的图都有的词是界面框架（导航菜单、页头），不参与比对 */
    public static final double CHROME_RATIO = 0.4;

    /**
     * 同一文档的识别文字里反复出现的词（软件截图的导航菜单等）：至少 3 张图、并且超过 {@value #CHROME_RATIO} 的图都有。
     */
    public static Set<String> chromeTokens(List<String> figureTexts) {
        return chromeTokens(figureTexts, CHROME_RATIO, 3);
    }

    /** @param ratio 超过这个比例的图都有；@param minCount 且至少这么多张图都有 */
    public static Set<String> chromeTokens(List<String> figureTexts, double ratio, int minCount) {
        if (figureTexts == null || figureTexts.size() < 3) {
            return Set.of();
        }
        Map<String, Integer> df = new HashMap<>();
        int n = 0;
        for (String t : figureTexts) {
            if (t == null || t.isBlank()) {
                continue;
            }
            n++;
            for (String tok : new HashSet<>(clean(ChineseTokenizer.tokenize(t)))) {
                df.merge(tok, 1, Integer::sum);
            }
        }
        if (n < 3) {
            return Set.of();
        }
        int limit = Math.max(minCount, (int) Math.ceil(n * ratio));
        Set<String> out = new HashSet<>();
        df.forEach((tok, c) -> {
            if (c >= limit) {
                out.add(tok);
            }
        });
        return out;
    }

    /** @param ignore 不参与比对的词（{@link #chromeTokens}） */
    public static MatchResult matchRecognized(String text, String description, List<ChunkText> chunks,
                                              double minScore, double minRatio, Set<String> ignore) {
        return matchRecognized(text, description, chunks, minScore, minRatio, ignore, null);
    }

    /** @param figurePage 图片在 PDF 的第几页（0 起）；为空时不用位置佐证 */
    public static MatchResult matchRecognized(String text, String description, List<ChunkText> chunks,
                                              double minScore, double minRatio, Set<String> ignore, Integer figurePage) {
        if (chunks == null || chunks.isEmpty()) {
            return new MatchResult(List.of(), "NO_MATCH", 0, 0, null);
        }
        String plain = text == null ? "" : text.replaceAll("[\\s\\p{P}\\p{S}]+", "");
        if (plain.codePointCount(0, plain.length()) < MIN_TEXT_CHARS) {
            return new MatchResult(List.of(), "NO_TEXT", 0, 0, null);
        }
        int n = chunks.size();
        List<Set<String>> chunkTokens = new ArrayList<>(n);
        Map<String, Integer> df = new HashMap<>();
        for (ChunkText c : chunks) {
            Set<String> tokens = new HashSet<>(clean(ChineseTokenizer.tokenize(c.text() == null ? "" : c.text())));
            chunkTokens.add(tokens);
            for (String t : tokens) {
                df.merge(t, 1, Integer::sum);
            }
        }
        Map<String, Double> query = new LinkedHashMap<>();
        for (String t : clean(ChineseTokenizer.tokenize(text == null ? "" : text))) {
            query.merge(t, 1.0, Math::max);
        }
        for (String t : clean(ChineseTokenizer.tokenize(description == null ? "" : description))) {
            query.merge(t, 0.5, Math::max);
        }
        if (ignore != null && !ignore.isEmpty()) {
            query.keySet().removeIf(ignore::contains);
        }
        // 常见词去掉；切片太少时「大多数切片都有」不可靠，不判断
        if (n >= 5) {
            query.keySet().removeIf(t -> df.getOrDefault(t, 0) > n * COMMON_RATIO);
        }
        long strongTokens = query.entrySet().stream().filter(e -> e.getValue() >= 1.0).count();
        if (query.size() < MIN_TOKENS || strongTokens == 0 && text != null && !text.isBlank() && query.size() < MIN_TOKENS * 2) {
            return new MatchResult(List.of(), "NO_TEXT", 0, 0, null);
        }
        double total = 0;
        Map<String, Double> idf = new HashMap<>();
        for (Map.Entry<String, Double> e : query.entrySet()) {
            int d = df.getOrDefault(e.getKey(), 0);
            double w = Math.log(1 + (n - d + 0.5) / (d + 0.5));
            idf.put(e.getKey(), w);
            total += w * e.getValue();
        }
        if (total <= 0) {
            return new MatchResult(List.of(), "NO_TEXT", 0, 0, null);
        }
        double[] scores = new double[n];
        for (int i = 0; i < n; i++) {
            double s = 0;
            for (Map.Entry<String, Double> e : query.entrySet()) {
                if (chunkTokens.get(i).contains(e.getKey())) {
                    s += idf.get(e.getKey()) * e.getValue();
                }
            }
            scores[i] = s / total;
        }
        int best = -1;
        for (int i = 0; i < n; i++) {
            if (best < 0 || scores[i] > scores[best]) {
                best = i;
            }
        }
        double bestScore = scores[best];
        // 第二名：和第一名同属一个父块或相邻的不算
        double second = 0;
        for (int i = 0; i < n; i++) {
            if (i != best && !samePlace(chunks.get(i), chunks.get(best))) {
                second = Math.max(second, scores[i]);
            }
        }
        ChunkText bestChunk = chunks.get(best);
        // 图片在分块的页码范围内，或在它结尾的下一页
        boolean nearPage = figurePage != null && bestChunk.pageIndex() != null && bestChunk.pageIndex() <= figurePage
                && bestChunk.pageDistance(figurePage) <= 1;
        double floor = nearPage ? Math.min(minScore, NEAR_PAGE_MIN_SCORE) : minScore;
        List<Scored> top = topPlaces(scores, chunks);
        if (bestScore < floor || second > 0 && bestScore < second * minRatio) {
            return new MatchResult(List.of(), "NO_MATCH", round(bestScore), round(second), chunks.get(best).id(), top);
        }
        return new MatchResult(List.of(new Scored(chunks.get(best).id(), round(bestScore))), null,
                round(bestScore), round(second), chunks.get(best).id(), top);
    }

    /**
     * 按位置找图片属于哪个分块：图片紧前的正文（anchorBefore）出现在哪个分块里。
     * 从末尾取 30、20、12 个字依次找；同时出现在多个分块（重叠、重复段落）时取页码离图片最近的。
     * 找不到返回空。
     */
    public static Optional<String> anchorChunk(String anchor, List<ChunkText> chunks, Integer figurePage, boolean fromEnd) {
        return anchorChunk(anchor, chunks, figurePage, fromEnd, null);
    }

    /** 分块标题（第一行）里有没有图片所在章节的最后一级标题 */
    static boolean inSection(ChunkText c, String section) {
        if (section == null || section.isBlank() || c.text() == null) {
            return false;
        }
        int k = section.lastIndexOf('›');
        String leaf = squash(k >= 0 ? section.substring(k + 1) : section);
        if (leaf.length() < 2) {
            return false;
        }
        int nl = c.text().indexOf('\n');
        return squash(nl > 0 ? c.text().substring(0, nl) : c.text()).contains(leaf);
    }

    /**
     * @param section 图片所在章节（Word 取图时记的标题路径）。Word 没有页码，同一句话出现在几个分块里时，
     *                优先取标题和图片同一章节的分块
     */
    public static Optional<String> anchorChunk(String anchor, List<ChunkText> chunks, Integer figurePage, boolean fromEnd,
                                               String section) {
        if (anchor == null || anchor.isBlank() || chunks == null || chunks.isEmpty()) {
            return Optional.empty();
        }
        String a = squash(anchor);
        List<String> texts = new ArrayList<>(chunks.size());
        for (ChunkText c : chunks) {
            texts.add(squash(c.text()));
        }
        for (int len : new int[]{30, 20, 12}) {
            if (a.length() < len && len != 12) {
                continue;
            }
            if (a.length() < 8) {
                return Optional.empty();
            }
            String key = a.length() <= len ? a : fromEnd ? a.substring(a.length() - len) : a.substring(0, len);
            ChunkText best = null;
            int bestDist = Integer.MAX_VALUE;
            for (int i = 0; i < chunks.size(); i++) {
                if (!texts.get(i).contains(key)) {
                    continue;
                }
                ChunkText c = chunks.get(i);
                int dist = c.pageDistance(figurePage);
                if (figurePage == null && section != null) {
                    // 没有页码：同章节的算近
                    dist = inSection(c, section) ? 0 : 1;
                }
                // 同样近时，紧前正文取靠后的分块（图片跟在它后面），紧后正文取靠前的
                if (best == null || dist < bestDist || dist == bestDist && (fromEnd ? c.index() > best.index() : c.index() < best.index())) {
                    best = c;
                    bestDist = dist;
                }
            }
            if (best != null && (figurePage == null || bestDist <= 2 || best.pageIndex() == null)) {
                return Optional.of(best.id());
            }
        }
        return Optional.empty();
    }

    /**
     * 按位置找图片所属的分块：先用紧前正文（并处理分块切在标题和配图之间的情况），找不到再用紧后正文。
     * 数字标牌手册 103 张应配图的离线评测：只用位置时覆盖 83/103，正确率 83/101；只用文字时覆盖 39/103，正确率 39/55。
     */
    public static Optional<String> positionChunk(String anchorBefore, String anchorAfter, List<ChunkText> chunks, Integer figurePage) {
        Optional<String> before = anchorChunk(anchorBefore, chunks, figurePage, true);
        if (before.isPresent()) {
            return Optional.of(preferNextSection(anchorBefore, before.get(), chunks));
        }
        return anchorChunk(anchorAfter, chunks, figurePage, false);
    }

    /**
     * 识别出文字后校正按位置的关联：文字比对最像的分块就在紧前正文或紧后正文所在分块旁边
     * （同一父块，或序号相差不超过 1）时，取文字比对的分块。图片常落在相邻两个小节的交界处，位置只能定到附近，
     * 图里的文字更能说明它属于哪一节。离可能位置都远的文字命中不采用（多半是界面词、通用词撞上的）。
     * 数字标牌手册离线评测：正确 83→88，错 19→14。
     */
    public static Optional<String> refineByText(String anchorBefore, String anchorAfter, String textChunkId,
                                                List<ChunkText> chunks, Integer figurePage) {
        return refineByText(anchorBefore, anchorAfter, textChunkId, chunks, figurePage, null);
    }

    public static Optional<String> refineByText(String anchorBefore, String anchorAfter, String textChunkId,
                                                List<ChunkText> chunks, Integer figurePage, String section) {
        if (textChunkId == null || chunks == null) {
            return Optional.empty();
        }
        ChunkText text = find(chunks, textChunkId);
        if (text == null) {
            return Optional.empty();
        }
        Optional<String> before = anchorChunk(anchorBefore, chunks, figurePage, true, section)
                .map(id -> preferNextSection(anchorBefore, id, chunks));
        Optional<String> after = anchorChunk(anchorAfter, chunks, figurePage, false, section);
        for (Optional<String> p : List.of(before, after)) {
            ChunkText c = p.map(id -> find(chunks, id)).orElse(null);
            if (c != null && samePlace(text, c)) {
                return Optional.of(textChunkId);
            }
        }
        return Optional.empty();
    }

    /** 关联候选：source 为 BEFORE（紧前正文）、AFTER（紧后正文）、TEXT（图里文字比对）、CAPTION（图注） */
    public record Candidate(String chunkId, String source, Double score) {
    }

    /** 不自动确定、要人看一眼的原因：紧前正文找不到 / 紧前紧后落在不同分块且图里文字没能分出来 */
    public static final String REVIEW_NO_BEFORE = "NO_BEFORE";
    public static final String REVIEW_SPLIT = "SPLIT";
    /** 分块重建后人工关联的那一段找不到或分不出来，等人重新选 */
    public static final String REVIEW_REMAP = "REMAP";

    /**
     * 按位置关联的结论：chunkId 为空表示没有位置可用。rule 为 TEXT_NEAR（文字命中在位置旁边，取文字）、
     * BEFORE、AFTER。review 不为空时仍按 chunkId 关联（最可能的那段），但列入「待确认」。
     * 数字标牌手册 103 张：列入待确认 32 张，其中关错 8 张（全部关错共 14 张）；不列入的 71 张里关错 6 张。
     */
    public record PositionDecision(String chunkId, String rule, String review, List<Candidate> candidates, List<String> notes) {
    }

    public static PositionDecision decidePosition(String anchorBefore, String anchorAfter, MatchResult text,
                                                  List<ChunkText> chunks, Integer figurePage) {
        return decidePosition(anchorBefore, anchorAfter, text, chunks, figurePage, null);
    }

    /** @param section 图片所在章节，Word 没有页码时用来区分同一句话出现在几处 */
    public static PositionDecision decidePosition(String anchorBefore, String anchorAfter, MatchResult text,
                                                  List<ChunkText> chunks, Integer figurePage, String section) {
        List<Candidate> candidates = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Optional<String> rawBefore = anchorChunk(anchorBefore, chunks, figurePage, true, section);
        String before = rawBefore.map(id -> preferNextSection(anchorBefore, id, chunks)).orElse(null);
        String after = anchorChunk(anchorAfter, chunks, figurePage, false, section).orElse(null);
        String textChunk = text != null && text.matched() ? text.bestChunkId() : null;
        if (before != null) {
            candidates.add(new Candidate(before, "BEFORE", null));
            if (!before.equals(rawBefore.get())) {
                notes.add("紧前正文里有下一小节的标题，归到下一小节");
            }
        }
        if (after != null && !after.equals(before)) {
            candidates.add(new Candidate(after, "AFTER", null));
        }
        if (textChunk != null) {
            candidates.add(new Candidate(textChunk, "TEXT", text.best()));
        }
        String chosen;
        String rule;
        if (refineByText(anchorBefore, anchorAfter, textChunk, chunks, figurePage, section).isPresent()) {
            chosen = textChunk;
            rule = "TEXT_NEAR";
        } else {
            if (textChunk != null) {
                notes.add("图里文字最像的分块离图片位置太远，没有采用");
            }
            chosen = before != null ? before : after;
            rule = before != null ? "BEFORE" : after != null ? "AFTER" : null;
        }
        String review = null;
        if (chosen != null) {
            if (before == null) {
                review = REVIEW_NO_BEFORE;
            } else if (after != null && !after.equals(before) && !"TEXT_NEAR".equals(rule)) {
                review = REVIEW_SPLIT;
            }
        }
        return new PositionDecision(chosen, rule, review, candidates, notes);
    }

    /** 重建后找回人工关联的分块：chunkId 为唯一找到的新分块；为空时 options 是可能的几段（0 段表示找不到） */
    public record Remap(String chunkId, List<String> options) {
    }

    /**
     * 按人工关联时记下的分块开头、结尾在新分块里找：开头 30 字只出现在一段里就是它；多段都有时再用结尾 30 字区分；
     * 开头找不到（分块边界变了）时只用结尾找。找不到或分不出来时不自动改挂。
     */
    public static Remap remap(String head, String tail, List<ChunkText> chunks) {
        String h = squash(head);
        String t = squash(tail);
        String hk = h.length() > 30 ? h.substring(0, 30) : h;
        String tk = t.length() > 30 ? t.substring(t.length() - 30) : t;
        List<ChunkText> byHead = hk.length() >= 8 ? chunks.stream().filter(c -> squash(c.text()).contains(hk)).toList() : List.of();
        if (byHead.size() == 1) {
            return new Remap(byHead.get(0).id(), List.of(byHead.get(0).id()));
        }
        List<ChunkText> pool = byHead.isEmpty() ? chunks : byHead;
        List<ChunkText> byTail = tk.length() >= 8 ? pool.stream().filter(c -> squash(c.text()).contains(tk)).toList() : List.of();
        if (byTail.size() == 1) {
            return new Remap(byTail.get(0).id(), List.of(byTail.get(0).id()));
        }
        List<ChunkText> options = !byTail.isEmpty() ? byTail : byHead;
        return new Remap(null, options.stream().limit(SUGGEST_MAX).map(ChunkText::id).toList());
    }

    private static ChunkText find(List<ChunkText> chunks, String id) {
        for (ChunkText c : chunks) {
            if (c.id().equals(id)) {
                return c;
            }
        }
        return null;
    }

    /**
     * 紧前正文落在分块 A 的末尾，但其中出现了下一个分块 B 所在小节的标题（「2.3.3.1 精准标签设置」）时，
     * 图片属于新的小节 B：分块切在了标题和配图之间。
     */
    public static String preferNextSection(String anchorBefore, String chunkId, List<ChunkText> chunks) {
        if (anchorBefore == null || chunkId == null) {
            return chunkId;
        }
        for (int i = 0; i < chunks.size() - 1; i++) {
            if (!chunks.get(i).id().equals(chunkId)) {
                continue;
            }
            String leafHere = titleLeaf(chunks.get(i).text());
            String leafNext = titleLeaf(chunks.get(i + 1).text());
            if (leafNext != null && leafNext.length() >= 2 && !leafNext.equals(leafHere)
                    && squash(anchorBefore).contains(squash(leafNext))) {
                return chunks.get(i + 1).id();
            }
            return chunkId;
        }
        return chunkId;
    }

    /** 分块索引文字第一行（上下文标题）的最后一级：「文档 › 章 › 节」→「节」 */
    static String titleLeaf(String indexText) {
        if (indexText == null) {
            return null;
        }
        int nl = indexText.indexOf('\n');
        if (nl <= 0) {
            return null;
        }
        String title = indexText.substring(0, nl);
        int k = title.lastIndexOf('›');
        return k >= 0 ? title.substring(k + 1).strip() : null;
    }

    /** 去掉空白、Markdown 标题符号和项目符号，便于和 PDF 原文比较 */
    static String squash(String s) {
        return s == null ? "" : s.replaceAll("[\\s#\\u2022\\uf06c\\uf0d8\\uf0b7]+", "").toLowerCase(Locale.ROOT);
    }

    static boolean samePlace(ChunkText a, ChunkText b) {
        if (a.parentId() != null && a.parentId().equals(b.parentId())) {
            return true;
        }
        return Math.abs(a.index() - b.index()) <= 1;
    }

    /** 去掉单个字母、短纯数字（引脚号、序号）、标点和单字 */
    static List<String> clean(List<String> tokens) {
        Set<String> out = new LinkedHashSet<>();
        for (String raw : tokens) {
            String t = raw.strip().toLowerCase(Locale.ROOT);
            if (t.isEmpty()) {
                continue;
            }
            if (t.matches("\\d{1,3}")) {
                continue;
            }
            if (t.matches("[a-z]")) {
                continue;
            }
            if (t.codePointCount(0, t.length()) < 2 && !t.matches("\\d{4,}")) {
                continue;
            }
            if (t.matches("[\\p{P}\\p{S}]+")) {
                continue;
            }
            out.add(t);
        }
        return new ArrayList<>(out);
    }

    private static double round(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
