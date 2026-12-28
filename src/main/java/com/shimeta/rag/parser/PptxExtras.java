package com.shimeta.rag.parser;

import org.apache.poi.ooxml.POIXMLDocumentPart;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFGraphicFrame;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * PPTX 里图片之外的内容（M1b 补齐）：
 * <ul>
 *   <li>图表、SmartArt 的文字（图表标题、系列名、类目、数值；SmartArt 每个框里的字）放进正文，能被检索到；</li>
 *   <li>有图表或 SmartArt 的幻灯片整页渲染成一张图，作为这一页的配图（图表、SmartArt、矢量图本身取不出来）；</li>
 *   <li>图片的替代文字（PowerPoint「编辑替代文字」）当图注用。</li>
 * </ul>
 */
public final class PptxExtras {

    private static final Logger log = LoggerFactory.getLogger(PptxExtras.class);
    private static final Pattern A_T = Pattern.compile("<a:t>([^<]*)</a:t>");
    private static final Pattern C_V = Pattern.compile("<c:v>([^<]*)</c:v>");
    private static final Pattern DESCR = Pattern.compile("<p:cNvPr\\b[^>]*\\bdescr=\"([^\"]*)\"");
    /** 整页截图的宽度（像素） */
    static final int SNAPSHOT_WIDTH = 1280;
    /** 每页图表 / SmartArt 文字最多多少字 */
    static final int MAX_EXTRA_CHARS = 800;

    private PptxExtras() {
    }

    /** 这一页有没有图表或 SmartArt（表格不算，表格的字已经读进正文） */
    public static boolean hasGraphic(XSLFSlide slide) {
        return hasGraphic(slide.getShapes());
    }

    private static boolean hasGraphic(List<XSLFShape> shapes) {
        for (XSLFShape s : shapes) {
            if (s instanceof XSLFGroupShape g && hasGraphic(g.getShapes())) {
                return true;
            }
            if (s instanceof XSLFGraphicFrame && !(s instanceof XSLFTable)) {
                return true;
            }
        }
        return false;
    }

    /** 图表文字：「图表：标题 / 系列 / 类目 / 数值」，SmartArt 文字：「图示：框 1 / 框 2」；都没有返回空字符串 */
    public static String graphicText(XSLFSlide slide) {
        Set<String> chart = new LinkedHashSet<>();
        Set<String> diagram = new LinkedHashSet<>();
        for (POIXMLDocumentPart.RelationPart rp : slide.getRelationParts()) {
            POIXMLDocumentPart part = rp.getDocumentPart();
            String type;
            try {
                type = part.getPackagePart().getContentType();
            } catch (RuntimeException e) {
                continue;
            }
            boolean isChart = type != null && type.contains("drawingml.chart+xml");
            boolean isDiagram = type != null && type.contains("diagramData+xml");
            if (!isChart && !isDiagram) {
                continue;
            }
            String xml;
            try (InputStream in = part.getPackagePart().getInputStream()) {
                xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                log.debug("读取幻灯片图表失败: {}", e.getMessage());
                continue;
            }
            Set<String> into = isChart ? chart : diagram;
            collect(A_T.matcher(xml), into);
            if (isChart) {
                collect(C_V.matcher(xml), into);
            }
        }
        StringBuilder sb = new StringBuilder();
        if (!chart.isEmpty()) {
            sb.append("图表：").append(String.join(" / ", chart)).append('\n');
        }
        if (!diagram.isEmpty()) {
            sb.append("图示：").append(String.join(" / ", diagram)).append('\n');
        }
        String s = sb.toString().strip();
        return s.length() > MAX_EXTRA_CHARS ? s.substring(0, MAX_EXTRA_CHARS) + "…" : s;
    }

    private static void collect(Matcher m, Set<String> into) {
        while (m.find()) {
            String t = unescape(m.group(1)).strip();
            if (!t.isEmpty()) {
                into.add(t);
            }
        }
    }

    private static String unescape(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
    }

    /** 图片的替代文字（描述）；没有、或是默认的文件名时返回空 */
    public static String pictureAlt(XSLFPictureShape pic) {
        try {
            Matcher m = DESCR.matcher(pic.getXmlObject().xmlText());
            if (!m.find()) {
                return null;
            }
            String alt = unescape(m.group(1)).strip().replaceAll("\\s+", " ");
            return ZipDocument.usefulAlt(alt) ? (alt.length() > 200 ? alt.substring(0, 200) : alt) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 整页渲染成 PNG（宽 1280 像素）；渲染失败返回空 */
    public static byte[] snapshot(XMLSlideShow show, XSLFSlide slide) {
        try {
            Dimension size = show.getPageSize();
            double scale = (double) SNAPSHOT_WIDTH / Math.max(1, size.width);
            int w = SNAPSHOT_WIDTH;
            int h = (int) Math.max(1, Math.round(size.height * scale));
            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.setPaint(java.awt.Color.WHITE);
                g.fillRect(0, 0, w, h);
                g.scale(scale, scale);
                slide.draw(g);
            } finally {
                g.dispose();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(img, "png", out);
            return out.toByteArray();
        } catch (Throwable e) {
            // 字体缺失、POI 不支持的图形等：不影响其他图片
            log.debug("渲染幻灯片失败: {}", e.getMessage());
            return null;
        }
    }
}
