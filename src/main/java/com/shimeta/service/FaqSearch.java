package com.shimeta.service;

import com.shimeta.model.KnowledgeFaq;

import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * FAQ 列表搜索：按问题、按答案或综合（问题和答案都查）。
 * <ul>
 *   <li>关键词按空格拆成多个词，每个词都要命中（「三丽鸥 营业时间」= 同时含两个词）。</li>
 *   <li>比较前统一全角半角、大小写，并忽略文本里的空白，「Ｗｉ－Ｆｉ」能搜到「wi-fi」。</li>
 *   <li>综合搜索时，问题里命中的排在只在答案里命中的前面；问题与关键词完全相同的排最前。</li>
 *   <li>没有关键词时不排序打分，按原来的创建时间倒序。</li>
 * </ul>
 */
public final class FaqSearch {

    /** 关键词最多拆成的词数，防止超长输入拖慢搜索 */
    static final int MAX_TERMS = 10;

    public enum Scope {
        ALL, QUESTION, ANSWER;

        /** question / answer / all（默认），也接受中文「问题」「答案」「综合」 */
        public static Scope parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return ALL;
            }
            return switch (raw.strip().toLowerCase(Locale.ROOT)) {
                case "question", "q", "问题" -> QUESTION;
                case "answer", "a", "答案", "回答" -> ANSWER;
                default -> ALL;
            };
        }
    }

    private FaqSearch() {
    }

    static String norm(String s) {
        if (s == null) {
            return "";
        }
        return Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }

    /** 拆词：按空白拆开、规范化、去重，最多 10 个 */
    public static List<String> terms(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String part : Normalizer.normalize(keyword, Normalizer.Form.NFKC).strip().split("\\s+")) {
            String t = norm(part);
            if (!t.isEmpty()) {
                out.add(t);
            }
            if (out.size() >= MAX_TERMS) {
                break;
            }
        }
        return List.copyOf(out);
    }

    /** 相关度分数，-1 表示不匹配 */
    static int score(KnowledgeFaq f, List<String> terms, String phrase, Scope scope) {
        String q = norm(f.getQuestion());
        String a = norm(f.getAnswer());
        // 相似问法按问题算（命中时列表仍显示标准问），完全相同的加分只看标准问
        String qa = f.getAliases() == null || f.getAliases().isEmpty() ? q
                : q + "\n" + String.join("\n", f.getAliases().stream().map(FaqSearch::norm).toList());
        int score = 0;
        for (String t : terms) {
            boolean inQ = scope != Scope.ANSWER && qa.contains(t);
            boolean inA = scope != Scope.QUESTION && a.contains(t);
            if (!inQ && !inA) {
                return -1;
            }
            score += (inQ ? 100 : 0) + (inA ? 10 : 0);
        }
        if (scope != Scope.ANSWER && !phrase.isEmpty()) {
            if (q.equals(phrase)) {
                score += 1000;
            } else if (q.startsWith(phrase)) {
                score += 300;
            } else if (q.contains(phrase)) {
                score += 200;
            }
        }
        if (scope == Scope.ANSWER && !phrase.isEmpty() && a.contains(phrase)) {
            score += 50;
        }
        return score;
    }

    /** 过滤并按相关度（相同时按创建时间倒序）排序 */
    public static List<KnowledgeFaq> filter(List<KnowledgeFaq> faqs, String keyword, Scope scope) {
        List<String> terms = terms(keyword);
        if (terms.isEmpty()) {
            return faqs;
        }
        String phrase = norm(keyword);
        record Hit(KnowledgeFaq faq, int score) {
        }
        List<Hit> hits = new ArrayList<>();
        for (KnowledgeFaq f : faqs) {
            int s = score(f, terms, phrase, scope);
            if (s >= 0) {
                hits.add(new Hit(f, s));
            }
        }
        hits.sort(Comparator.comparingInt(Hit::score).reversed()
                .thenComparing(h -> h.faq().getCreatedAt(), Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder())));
        return hits.stream().map(Hit::faq).toList();
    }
}
