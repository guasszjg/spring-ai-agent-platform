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
    public record ChunkText(String id, String parentId, int index, String text) {
    }

    public record Scored(String chunkId, double score) {
    }

    /** 识别结果比对：linked 为空时 reason 说明原因（NO_TEXT / NO_MATCH） */
    public record MatchResult(List<Scored> linked, String reason, double best, double second) {
        public boolean matched() {
            return !linked.isEmpty();
        }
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
        List<String> out = new ArrayList<>();
        if (caption == null || caption.isBlank()) {
            return out;
        }
        String cap = compact(caption);
        Optional<String> no = figureNumber(caption);
        for (ChunkText c : chunks) {
            String text = compact(c.text());
            if (text.isEmpty()) {
                continue;
            }
            boolean hit = cap.length() >= 4 && text.contains(cap);
            if (!hit && no.isPresent()) {
                Matcher m = FIGURE_NO.matcher(c.text());
                while (m.find()) {
                    if (normalizeNo(m.group(1)).equals(no.get())) {
                        hit = true;
                        break;
                    }
                }
            }
            if (hit) {
                out.add(c.id());
            }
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
        if (chunks == null || chunks.isEmpty()) {
            return new MatchResult(List.of(), "NO_MATCH", 0, 0);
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
        // 常见词去掉；切片太少时「大多数切片都有」不可靠，不判断
        if (n >= 5) {
            query.keySet().removeIf(t -> df.getOrDefault(t, 0) > n * COMMON_RATIO);
        }
        long strongTokens = query.entrySet().stream().filter(e -> e.getValue() >= 1.0).count();
        if (query.size() < MIN_TOKENS || strongTokens == 0 && text != null && !text.isBlank() && query.size() < MIN_TOKENS * 2) {
            return new MatchResult(List.of(), "NO_TEXT", 0, 0);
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
            return new MatchResult(List.of(), "NO_TEXT", 0, 0);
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
        if (bestScore < minScore || second > 0 && bestScore < second * minRatio) {
            return new MatchResult(List.of(), "NO_MATCH", round(bestScore), round(second));
        }
        return new MatchResult(List.of(new Scored(chunks.get(best).id(), round(bestScore))), null,
                round(bestScore), round(second));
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
