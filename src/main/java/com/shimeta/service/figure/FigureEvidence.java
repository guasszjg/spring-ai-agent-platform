package com.shimeta.service.figure;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.KnowledgeFigure;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图片关联依据（knowledge_figures.link_evidence）的读写。
 * rule：MANUAL / CAPTION / TEXT_NEAR / BEFORE / AFTER / TEXT / NONE；candidates：[{chunkId, source, score}]；notes：没采用的原因等。
 */
final class FigureEvidence {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private FigureEvidence() {
    }

    static void record(KnowledgeFigure f, String rule, String review, List<FigureMatcher.Candidate> candidates, List<String> notes) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rule", rule);
        List<Map<String, Object>> cs = new ArrayList<>();
        for (FigureMatcher.Candidate c : candidates == null ? List.<FigureMatcher.Candidate>of() : candidates) {
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("chunkId", c.chunkId());
            cm.put("source", c.source());
            cm.put("score", c.score());
            cs.add(cm);
        }
        m.put("candidates", cs);
        List<Object> allNotes = new ArrayList<>(notes == null ? List.of() : notes);
        // 视觉复核的结论跟着这张图走：重新比对时保留，不再重复调用模型
        Map<String, Object> old = read(f.getLinkEvidence());
        if (old != null && old.get("vlmReview") instanceof Map<?, ?> vr) {
            m.put("vlmReview", vr);
            if (review != null) {
                allNotes.add("视觉模型复核过：" + (vr.get("choice") == null ? "候选都不像" : "选过一段")
                        + "（" + vr.get("reason") + "），请人工确认");
            }
        }
        m.put("notes", allNotes);
        try {
            f.setLinkEvidence(MAPPER.writeValueAsString(m));
        } catch (Exception e) {
            f.setLinkEvidence(null);
        }
        f.setLinkReview(review);
    }

    static void record(KnowledgeFigure f, FigureMatcher.PositionDecision d) {
        record(f, d.rule(), d.review(), d.candidates(), d.notes());
    }

    /** 按文字比对的结果：关联上的分块和最高分；没关联时记原因 */
    static void recordText(KnowledgeFigure f, FigureMatcher.MatchResult m, String review) {
        List<FigureMatcher.Candidate> cs = new ArrayList<>();
        for (FigureMatcher.Scored s : m.linked()) {
            cs.add(new FigureMatcher.Candidate(s.chunkId(), "TEXT", s.score()));
        }
        if (cs.isEmpty()) {
            // 没关联：按图里文字最像的至多 3 处给人选
            for (FigureMatcher.Scored s : m.top() == null ? List.<FigureMatcher.Scored>of() : m.top()) {
                cs.add(new FigureMatcher.Candidate(s.chunkId(), "SUGGEST", s.score()));
            }
        }
        List<String> notes = new ArrayList<>();
        if (!m.matched()) {
            notes.add("NO_TEXT".equals(m.reason()) ? "图里没有可比对的文字（或只有界面菜单词）"
                    : String.format("图里文字和各分块都不够像，或最像的两段分不出高下（最高 %.2f，第二 %.2f）", m.best(), m.second()));
        } else if (review != null) {
            notes.add("找不到图片紧前紧后的正文，只靠图里文字");
        }
        record(f, m.matched() ? "TEXT" : "NONE", review, cs, notes);
    }

    /** 重建后没找回的人工关联（原分块开头、结尾、操作人），下次重建再试 */
    static void putLost(KnowledgeFigure f, List<Map<String, Object>> lost) {
        Map<String, Object> m = read(f.getLinkEvidence());
        if (m == null) {
            m = new LinkedHashMap<>();
        }
        m.put("lost", lost);
        try {
            f.setLinkEvidence(MAPPER.writeValueAsString(m));
        } catch (Exception e) {
            // 保留原依据
        }
    }

    /** 人工修改前的关联（「撤销上一步」用），存在关联依据的 previous 里 */
    static void putPrevious(KnowledgeFigure f, Map<String, Object> previous) {
        Map<String, Object> m = read(f.getLinkEvidence());
        if (m == null) {
            m = new LinkedHashMap<>();
        }
        m.put("previous", previous);
        try {
            f.setLinkEvidence(MAPPER.writeValueAsString(m));
        } catch (Exception e) {
            // 保留原依据
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> previous(KnowledgeFigure f) {
        Map<String, Object> m = read(f.getLinkEvidence());
        return m != null && m.get("previous") instanceof Map<?, ?> p ? (Map<String, Object>) p : null;
    }

    /** 在关联依据的说明里加一句 */
    @SuppressWarnings("unchecked")
    static void addNote(KnowledgeFigure f, String note) {
        Map<String, Object> m = read(f.getLinkEvidence());
        if (m == null) {
            m = new LinkedHashMap<>();
        }
        List<Object> notes = m.get("notes") instanceof List<?> l ? new ArrayList<>((List<Object>) l) : new ArrayList<>();
        notes.add(note);
        m.put("notes", notes);
        write(f, m);
    }

    static void putValue(KnowledgeFigure f, String key, Object value) {
        Map<String, Object> m = read(f.getLinkEvidence());
        if (m == null) {
            m = new LinkedHashMap<>();
        }
        m.put(key, value);
        write(f, m);
    }

    private static void write(KnowledgeFigure f, Map<String, Object> m) {
        try {
            f.setLinkEvidence(MAPPER.writeValueAsString(m));
        } catch (Exception e) {
            // 保留原依据
        }
    }

    static Map<String, Object> read(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readValue(json, new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            return null;
        }
    }
}
