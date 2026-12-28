package com.shimeta.service.figure;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeChunkFigure;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.rag.parser.FigureExtractor;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeChunkFigureRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeFigureRepository;
import com.shimeta.storage.ObjectStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 视觉模型复核（高精度关联第二批）：位置拿不准的图（待确认），把原图和至多 3 段候选正文一起交给能看图的模型，
 * 让它选一段或回答「都不像」。
 * <ul>
 *   <li>只处理待确认、有候选、还没复核过的图；人工处理过的不碰；</li>
 *   <li>模型选的段号必须在候选里，否则当作「都不像」；选中后挂到那一段（关联方式 VLM_REVIEW），清掉待确认；</li>
 *   <li>「都不像」或调用失败：留在待确认，关联依据里记下模型的理由，不再重复调用；</li>
 *   <li>用知识库的图片识别模型（没有多模态模型时不做），遵守「允许云端识图」；调用次数和 token 计入知识库识图统计。</li>
 * </ul>
 */
@Component
public class FigureVisionReview {

    private static final Logger log = LoggerFactory.getLogger(FigureVisionReview.class);

    static final String PROMPT_HEAD = """
            这张图片来自一份产品手册或操作说明。下面是图片附近的几段正文，请判断图片最可能是哪一段的配图（截图、示意图、照片）。
            只看图片内容和正文是否在讲同一件事，不要因为都出现了菜单、按钮等通用界面就判断相同。
            只返回 JSON，不要其他文字：{"choice": 段号, "reason": "一句话理由"}。都不像时 choice 为 0。

            """;
    static final int SNIPPET_CHARS = 300;
    static final int MAX_CANDIDATES = 3;
    private static final Pattern CHOICE = Pattern.compile("\"choice\"\\s*:\\s*\"?(\\d+)");
    private static final Pattern REASON = Pattern.compile("\"reason\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private final KnowledgeFigureRepository figureRepository;
    private final KnowledgeChunkFigureRepository linkRepository;
    private final KnowledgeDocumentChunkRepository chunkRepository;
    private final KnowledgeBaseRepository kbRepository;
    private final ObjectStorageService storage;
    private final FigureRecognizers recognizers;
    private final FigurePipeline pipeline;
    private final TransactionTemplate tx;
    private final int maxSide;

    public FigureVisionReview(KnowledgeFigureRepository figureRepository, KnowledgeChunkFigureRepository linkRepository,
                              KnowledgeDocumentChunkRepository chunkRepository, KnowledgeBaseRepository kbRepository,
                              ObjectStorageService storage, FigureRecognizers recognizers, @Lazy FigurePipeline pipeline,
                              TransactionTemplate tx,
                              @org.springframework.beans.factory.annotation.Value("${app.figures.recognize-max-side:1568}") int maxSide) {
        this.figureRepository = figureRepository;
        this.linkRepository = linkRepository;
        this.chunkRepository = chunkRepository;
        this.kbRepository = kbRepository;
        this.storage = storage;
        this.recognizers = recognizers;
        this.pipeline = pipeline;
        this.tx = tx;
        this.maxSide = maxSide;
    }

    /** 候选分块 ID（关联依据里的，按出现顺序去重，至多 3 个） */
    static List<String> candidateIds(KnowledgeFigure f) {
        Set<String> out = new LinkedHashSet<>();
        Map<String, Object> ev = FigureEvidence.read(f.getLinkEvidence());
        if (ev != null && ev.get("candidates") instanceof List<?> cs) {
            for (Object c : cs) {
                if (c instanceof Map<?, ?> m && m.get("chunkId") instanceof String id && !"null".equals(id)) {
                    out.add(id);
                }
            }
        }
        return new ArrayList<>(out).subList(0, Math.min(MAX_CANDIDATES, out.size()));
    }

    static boolean reviewed(KnowledgeFigure f) {
        Map<String, Object> ev = FigureEvidence.read(f.getLinkEvidence());
        return ev != null && ev.get("vlmReview") != null;
    }

    /** 要复核的图：待确认、启用、有候选、没复核过；documentId 为空时整个知识库 */
    public List<KnowledgeFigure> targets(String kbId, String documentId) {
        List<KnowledgeFigure> out = new ArrayList<>();
        for (KnowledgeFigure f : documentId == null ? figureRepository.findByKnowledgeBaseId(kbId)
                : figureRepository.findByDocumentIdOrderByFigureNoAsc(documentId)) {
            if (f.getLinkReview() != null && !Boolean.FALSE.equals(f.getEnabled()) && !f.standalone()
                    && !reviewed(f) && !candidateIds(f).isEmpty()) {
                out.add(f);
            }
        }
        return out;
    }

    /** 文档识别完以后自动复核（知识库开了视觉复核时） */
    public void autoReview(String documentId) {
        List<KnowledgeFigure> figures = figureRepository.findByDocumentIdOrderByFigureNoAsc(documentId);
        if (figures.isEmpty()) {
            return;
        }
        KnowledgeBase kb = kbRepository.findById(figures.get(0).getKnowledgeBaseId()).orElse(null);
        if (kb == null || !Boolean.TRUE.equals(kb.getFigureVlmReview()) || recognizers.reviewer(kb, new ArrayList<>()) == null) {
            return;
        }
        List<String> ids = targets(kb.getId(), documentId).stream().map(KnowledgeFigure::getId).toList();
        if (!ids.isEmpty()) {
            log.info("视觉复核 doc={}：{} 张待确认的图", documentId, ids.size());
            pipeline.runAsync(() -> ids.forEach(this::reviewOne));
        }
    }

    /** 排队复核这些图（后台按顺序做） */
    public void enqueue(List<String> figureIds) {
        if (!figureIds.isEmpty()) {
            pipeline.runAsync(() -> figureIds.forEach(this::reviewOne));
        }
    }

    /** 复核一张图；失败时记下原因，不抛出 */
    void reviewOne(String figureId) {
        KnowledgeFigure f = figureRepository.findById(figureId).orElse(null);
        if (f == null || f.getLinkReview() == null || reviewed(f)) {
            return;
        }
        KnowledgeBase kb = kbRepository.findById(f.getKnowledgeBaseId()).orElse(null);
        if (kb == null) {
            return;
        }
        List<String> reasons = new ArrayList<>();
        FigureRecognizers.Recognizer r = recognizers.reviewer(kb, reasons);
        if (r == null) {
            log.info("视觉复核跳过 figure={}: {}", figureId, String.join("；", reasons));
            return;
        }
        List<String> cands = candidateIds(f);
        Map<String, String[]> text = new HashMap<>();
        for (var row : chunkRepository.findRowsByIdIn(cands)) {
            text.put(row.getId(), new String[]{row.getContextTitle(), row.getContent()});
        }
        List<String> alive = cands.stream().filter(text::containsKey).toList();
        if (alive.isEmpty()) {
            return;
        }
        String version = f.getUpdatedAt() == null ? null : f.getUpdatedAt().toString();
        int choice;
        String reason;
        long tokens = 0;
        try {
            byte[] image;
            try (InputStream in = storage.getObject(f.getObjectKey())) {
                image = FigureExtractor.forRecognition(in.readAllBytes(), maxSide);
            }
            String mime = "jpg".equals(FigureExtractor.sniffFormat(image)) ? "image/jpeg" : "image/png";
            String dataUri = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(image);
            var c = recognizers.gateway().recognizeImage(r.route(), prompt(alive, text), dataUri, 300, 90000);
            tokens = c.promptTokens() + c.completionTokens();
            int[] parsed = {0};
            reason = parse(c.content(), alive.size(), parsed);
            choice = parsed[0];
        } catch (Exception e) {
            log.warn("视觉复核失败 figure={}: {}", figureId, e.getMessage());
            choice = -1;
            reason = "调用失败：" + FigureRecognitionQueue.truncate(String.valueOf(e.getMessage()), 120);
        }
        int finalChoice = choice;
        String finalReason = reason;
        long finalTokens = tokens;
        tx.executeWithoutResult(s -> {
            KnowledgeFigure fresh = figureRepository.findById(figureId).orElse(null);
            // 复核期间有人改过（确认、改挂）就不动
            if (fresh == null || fresh.getLinkReview() == null || version != null && fresh.getUpdatedAt() != null
                    && !version.equals(fresh.getUpdatedAt().toString())) {
                return;
            }
            Map<String, Object> mark = new LinkedHashMap<>();
            mark.put("model", r.model());
            mark.put("choice", finalChoice > 0 ? alive.get(finalChoice - 1) : null);
            mark.put("reason", finalReason);
            if (finalChoice > 0) {
                String target = alive.get(finalChoice - 1);
                linkRepository.deleteAll(linkRepository.findByFigureIdIn(List.of(figureId)));
                linkRepository.flush();
                linkRepository.save(new KnowledgeChunkFigure(target, figureId, KnowledgeChunkFigure.VLM_REVIEW, 1.0));
                fresh.setLinkStatus(KnowledgeFigure.LINK_LINKED);
                fresh.setLinkReview(null);
                FigureEvidence.addNote(fresh, "视觉模型复核：选了这一段（" + finalReason + "）");
            } else if (finalChoice == 0) {
                FigureEvidence.addNote(fresh, "视觉模型复核：候选都不像（" + finalReason + "），请人工确认");
            } else {
                FigureEvidence.addNote(fresh, "视觉模型复核失败（" + finalReason + "），请人工确认");
            }
            // 调用失败不记「已复核」，下次可以再试
            if (finalChoice >= 0) {
                FigureEvidence.putValue(fresh, "vlmReview", mark);
            }
            figureRepository.save(fresh);
            if (finalChoice >= 0) {
                kbRepository.findById(fresh.getKnowledgeBaseId()).ifPresent(k -> {
                    k.setImageRecognitionCalls((k.getImageRecognitionCalls() == null ? 0 : k.getImageRecognitionCalls()) + 1);
                    k.setImageRecognitionTokens((k.getImageRecognitionTokens() == null ? 0 : k.getImageRecognitionTokens()) + finalTokens);
                    kbRepository.save(k);
                });
            }
        });
    }

    static String prompt(List<String> ids, Map<String, String[]> text) {
        StringBuilder sb = new StringBuilder(PROMPT_HEAD);
        for (int i = 0; i < ids.size(); i++) {
            String[] t = text.get(ids.get(i));
            String body = t[1] == null ? "" : t[1].replaceAll("\\s+", " ").strip();
            if (body.length() > SNIPPET_CHARS) {
                body = body.substring(0, SNIPPET_CHARS) + "…";
            }
            sb.append('[').append(i + 1).append("] ");
            if (t[0] != null && !t[0].isBlank()) {
                sb.append("（").append(t[0].strip()).append("）");
            }
            sb.append(body).append("\n\n");
        }
        return sb.toString();
    }

    /** 解析模型回答：段号写进 out[0]（不在 1～n 时为 0），返回理由 */
    static String parse(String content, int n, int[] out) {
        String s = content == null ? "" : content;
        Matcher m = CHOICE.matcher(s);
        int c = 0;
        if (m.find()) {
            try {
                c = Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
                c = 0;
            }
        }
        out[0] = c >= 1 && c <= n ? c : 0;
        Matcher r = REASON.matcher(s);
        String reason = r.find() ? r.group(1).replace("\\\"", "\"").replace("\\n", " ").strip() : "";
        if (reason.isEmpty()) {
            reason = m.find(0) ? "没有给理由" : "回答格式不对";
        }
        return reason.length() > 120 ? reason.substring(0, 120) : reason;
    }
}
