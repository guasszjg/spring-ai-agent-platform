package com.shimeta.service.figure;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.rag.SpringAiKnowledgeBaseProvider;
import com.shimeta.rag.pipeline.DocumentChunker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Collection;

/**
 * 图文知识库 M2：图中原样文字建成派生切片（可以交给模型），图片描述建成只用于召回的索引项。
 * 只在 图文模式 + 「检索图片文字」开启 + 图片启用 时存在；任何一项关掉就删除，所以关闭后立即不再召回。
 */
@Component
public class FigureDerivedChunks {

    private static final Logger log = LoggerFactory.getLogger(FigureDerivedChunks.class);

    private final SpringAiKnowledgeBaseProvider provider;

    public FigureDerivedChunks(SpringAiKnowledgeBaseProvider provider) {
        this.provider = provider;
    }

    /** @return 这张图现在有检索切片（建成功了）返回 true；不需要或失败返回 false */
    public boolean sync(KnowledgeBase kb, KnowledgeDocument doc, KnowledgeFigure f) {
        try {
            String content = wanted(kb, f) ? content(kb, f) : null;
            String description = content != null && Boolean.TRUE.equals(kb.getImageDescriptionRetrievalEnabled())
                    ? blankToNull(f.getDescription()) : null;
            Integer page = f.getPageIndex() == null ? null : f.getPageIndex() + 1;
            provider.replaceFigureChunks(kb.getId(), f.getChunkDocumentId(), f.getId(),
                    doc == null ? null : doc.getName(), contextTitle(doc, f), page, content, description, true);
            return content != null;
        } catch (RuntimeException e) {
            log.warn("更新图片派生切片失败 figure={}: {}", f.getId(), e.getMessage());
            return false;
        }
    }

    /** 图片库的图（一张图一条文档记录）：按检索切片有没有建成，更新文档的分块数 */
    static void updateImageItemCounts(KnowledgeDocument doc, KnowledgeFigure f, boolean indexed) {
        long n = indexed ? 1L : 0L;
        doc.setChunkCount(n);
        doc.setEnabledChunkCount(indexed && !Boolean.FALSE.equals(f.getEnabled()) ? n : 0L);
    }

    public void delete(String kbId, Collection<String> figureIds) {
        provider.deleteFigureChunks(kbId, figureIds);
    }

    static boolean wanted(KnowledgeBase kb, KnowledgeFigure f) {
        if (f.standalone()) {
            // 图片数据集：图片本身就是一条知识，不受「检索图片文字」开关影响；有说明、识别文字或描述才有可检索的内容
            return kb.textImageMode() && !Boolean.FALSE.equals(f.getEnabled())
                    && (blankToNull(f.getCaption()) != null || blankToNull(f.getRecognizedText()) != null
                    || blankToNull(f.getDescription()) != null);
        }
        return kb.textImageMode() && Boolean.TRUE.equals(kb.getImageTextRetrievalEnabled())
                && !Boolean.FALSE.equals(f.getEnabled())
                && (KnowledgeFigure.REC_TEXT.equals(f.getRecognitionStatus())
                || KnowledgeFigure.REC_NO_TEXT.equals(f.getRecognitionStatus()));
    }

    /**
     * 派生切片的内容：图中原样文字。没有文字但有描述、且描述参与检索时，用一句「图片：图注 / 章节 / 页码」
     * 作为占位，让描述索引项有可指向的目标（描述本身不交给模型）。
     */
    static String content(KnowledgeBase kb, KnowledgeFigure f) {
        if (f.standalone()) {
            // 人工写的说明在前，图中原样文字在后；都没有时用描述占位（描述本身不交给模型）
            String caption = blankToNull(f.getCaption());
            String text = blankToNull(f.getRecognizedText());
            String joined = caption == null ? text : text == null ? caption : caption.strip() + "\n" + text.strip();
            if (joined != null) {
                return joined.length() > 1500 ? joined.substring(0, 1500) : joined;
            }
            return blankToNull(f.getDescription()) != null ? "图片：" + label(f) : null;
        }
        String text = blankToNull(f.getRecognizedText());
        if (text != null) {
            return text.length() > 1500 ? text.substring(0, 1500) : text;
        }
        if (Boolean.TRUE.equals(kb.getImageDescriptionRetrievalEnabled()) && blankToNull(f.getDescription()) != null) {
            return "图片：" + label(f);
        }
        return null;
    }

    static String label(KnowledgeFigure f) {
        if (blankToNull(f.getCaption()) != null) {
            return f.getCaption().strip();
        }
        StringBuilder sb = new StringBuilder();
        if (blankToNull(f.getSectionTitle()) != null) {
            sb.append(f.getSectionTitle().strip());
        }
        if (f.getPageIndex() != null) {
            sb.append(sb.isEmpty() ? "" : " · ").append("第 ").append(f.getPageIndex() + 1).append(" 页");
        }
        return sb.isEmpty() ? (f.standalone() ? "上传图片" : "文档插图") : sb.toString();
    }

    static String contextTitle(KnowledgeDocument doc, KnowledgeFigure f) {
        String title = doc == null ? "" : DocumentChunker.documentTitle(doc.getName());
        StringBuilder sb = new StringBuilder(title == null ? "" : title);
        if (blankToNull(f.getSectionTitle()) != null) {
            sb.append(sb.isEmpty() ? "" : " › ").append(f.getSectionTitle().strip());
        }
        if (f.getPageIndex() != null) {
            sb.append(sb.isEmpty() ? "" : " › ").append("第 ").append(f.getPageIndex() + 1).append(" 页图片");
        } else {
            sb.append(sb.isEmpty() ? "" : " › ").append("图片");
        }
        String s = sb.toString();
        return s.length() > 280 ? s.substring(0, 280) : s;
    }

    static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }
}
