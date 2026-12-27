package com.shimeta.rag.parser;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.contentstream.operator.DrawObject;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.state.Concatenate;
import org.apache.pdfbox.contentstream.operator.state.Restore;
import org.apache.pdfbox.contentstream.operator.state.Save;
import org.apache.pdfbox.contentstream.operator.state.SetGraphicsStateParameters;
import org.apache.pdfbox.contentstream.operator.state.SetMatrix;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.util.Matrix;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFPicture;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 图文知识库：从 Word / 文字层 PDF 里取出内嵌位图，过滤装饰图，找明确图注（「图 3-2 …」「Figure 2 …」、Word 题注样式）。
 * 不改动正文解析结果。矢量图、扫描件本期不处理。
 * M1b：PPTX 取每张幻灯片上的图片（幻灯片标题当图注、章节），Markdown / HTML 以 zip 包（文档 + 图片）上传时取包内本地图片。
 */
public final class FigureExtractor {

    private static final Logger log = LoggerFactory.getLogger(FigureExtractor.class);

    /** 明确图注：「图 3-2 电源接线」「图3.1：…」「Figure 2. …」「Fig. 4 …」；「如下图」「见下图」不算 */
    static final Pattern CAPTION = Pattern.compile(
            "^(?:图|Figure|Fig\\.?)\\s*[0-9一二三四五六七八九十]+(?:\\s*[-.．—–_]\\s*[0-9]+)*(?:\\s|[:：.．、]|$).{0,120}",
            Pattern.CASE_INSENSITIVE);

    /** 像素太小的图（图标、项目符号）：宽或高小于该值，或面积小于 MIN_AREA */
    static final int MIN_SIDE = 24;
    static final int MIN_AREA = 40 * 40;
    /** 超过该像素数的图跳过（防止解码占满内存） */
    static final long MAX_PIXELS = 40_000_000L;
    /** 同一张图出现在这么多页及以上：Logo、页眉页脚图标 */
    static final int REPEATED_PAGES = 3;

    public record ExtractedFigure(byte[] bytes, String mimeType, int width, int height, Integer pageIndex,
                                  String sectionTitle, String caption, String sha256) {
    }

    public record Extraction(List<ExtractedFigure> figures, int decorative, int tooSmall, int failed, int overLimit) {
        static Extraction empty() {
            return new Extraction(List.of(), 0, 0, 0, 0);
        }
    }

    private FigureExtractor() {
    }

    public static boolean supports(String filename) {
        String ext = ext(filename);
        return "docx".equals(ext) || "pdf".equals(ext) || "pptx".equals(ext) || "zip".equals(ext);
    }

    public static Extraction extract(byte[] bytes, String filename, int maxFigures) {
        if (bytes == null || bytes.length == 0) {
            return Extraction.empty();
        }
        try {
            return switch (ext(filename)) {
                case "docx" -> fromDocx(bytes, maxFigures);
                case "pdf" -> fromPdf(bytes, maxFigures);
                case "pptx" -> fromPptx(bytes, maxFigures);
                case "zip" -> fromZip(bytes, maxFigures);
                default -> Extraction.empty();
            };
        } catch (Exception e) {
            log.warn("提取文档图片失败 file={}: {}", filename, e.getMessage());
            return Extraction.empty();
        }
    }

    public static boolean isCaption(String text) {
        if (text == null) {
            return false;
        }
        String t = text.strip();
        return t.length() >= 2 && t.length() <= 160 && CAPTION.matcher(t).matches();
    }

    // ==================== Word ====================

    private record DocxItem(XWPFPicture picture, String text, boolean caption, String section) {
    }

    private static Extraction fromDocx(byte[] bytes, int maxFigures) throws IOException {
        List<DocxItem> items = new ArrayList<>();
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            String[] headings = new String[7];
            for (IBodyElement element : doc.getBodyElements()) {
                if (element instanceof XWPFParagraph p) {
                    String text = p.getText() == null ? "" : p.getText().strip();
                    int level = DocumentParsingService.docxHeadingLevel(doc, p);
                    if (level > 0 && !text.isEmpty() && text.length() <= 80) {
                        headings[level] = text;
                        for (int l = level + 1; l < headings.length; l++) {
                            headings[l] = null;
                        }
                    }
                    addParagraph(items, doc, p, section(headings));
                } else if (element instanceof XWPFTable table) {
                    for (XWPFTableRow row : table.getRows()) {
                        for (XWPFTableCell cell : row.getTableCells()) {
                            for (XWPFParagraph p : cell.getParagraphs()) {
                                addParagraph(items, doc, p, section(headings));
                            }
                        }
                    }
                }
            }
            List<Raw> raws = new ArrayList<>();
            boolean[] usedCaption = new boolean[items.size()];
            for (int i = 0; i < items.size(); i++) {
                DocxItem item = items.get(i);
                if (item.picture() == null) {
                    continue;
                }
                String caption = null;
                // 紧跟在图片后面的图注优先，其次是紧挨在前面的
                if (i + 1 < items.size() && items.get(i + 1).caption() && !usedCaption[i + 1]) {
                    caption = items.get(i + 1).text();
                    usedCaption[i + 1] = true;
                } else if (i > 0 && items.get(i - 1).caption() && !usedCaption[i - 1]) {
                    caption = items.get(i - 1).text();
                    usedCaption[i - 1] = true;
                }
                byte[] data = item.picture().getPictureData() == null ? null : item.picture().getPictureData().getData();
                raws.add(new Raw(data, null, item.section(), caption, 1));
            }
            return finish(raws, Map.of(), 0, maxFigures);
        }
    }

    private static void addParagraph(List<DocxItem> items, XWPFDocument doc, XWPFParagraph p, String section) {
        String text = p.getText() == null ? "" : p.getText().strip();
        boolean captionStyle = isCaptionStyle(doc, p);
        boolean caption = !text.isEmpty() && (isCaption(text) || captionStyle && text.length() <= 160);
        List<XWPFPicture> pictures = new ArrayList<>();
        for (XWPFRun run : p.getRuns()) {
            pictures.addAll(run.getEmbeddedPictures());
        }
        if (pictures.isEmpty()) {
            if (!text.isEmpty()) {
                items.add(new DocxItem(null, text, caption, section));
            }
            return;
        }
        // 图片和图注写在同一段里（「[图] 图 2 设备外观」）
        for (XWPFPicture pic : pictures) {
            items.add(new DocxItem(pic, null, false, section));
        }
        if (caption) {
            items.add(new DocxItem(null, text, true, section));
        }
    }

    private static boolean isCaptionStyle(XWPFDocument doc, XWPFParagraph p) {
        try {
            String styleId = p.getStyleID();
            if (styleId == null || doc.getStyles() == null) {
                return false;
            }
            var style = doc.getStyles().getStyle(styleId);
            String name = style != null && style.getName() != null ? style.getName() : styleId;
            String n = name.toLowerCase(Locale.ROOT);
            return n.contains("caption") || n.contains("题注");
        } catch (Exception e) {
            return false;
        }
    }

    private static String section(String[] headings) {
        List<String> parts = new ArrayList<>();
        for (int l = 1; l < headings.length; l++) {
            if (headings[l] != null) {
                parts.add(headings[l]);
            }
        }
        if (parts.isEmpty()) {
            return null;
        }
        List<String> tail = parts.size() > 2 ? parts.subList(parts.size() - 2, parts.size()) : parts;
        String s = String.join(" › ", tail);
        return s.length() > 280 ? s.substring(0, 280) : s;
    }

    // ==================== PPTX（M1b） ====================

    private static Extraction fromPptx(byte[] bytes, int maxFigures) throws IOException {
        List<Raw> raws = new ArrayList<>();
        Map<String, java.util.Set<Integer>> slidesBySha = new HashMap<>();
        try (XMLSlideShow show = new XMLSlideShow(new ByteArrayInputStream(bytes))) {
            int index = 0;
            for (XSLFSlide slide : show.getSlides()) {
                String title = slideTitle(slide);
                // 图注 =「【第 N 页】 标题」：正文里每页都以它开头，图片按它关联到本页，标题相同的几页不会串
                String caption = slideMarker(index + 1) + (title.isEmpty() ? "" : " " + title);
                List<byte[]> pics = new ArrayList<>();
                collectPictures(slide.getShapes(), pics);
                for (byte[] data : pics) {
                    slidesBySha.computeIfAbsent(sha256(data), k -> new java.util.HashSet<>()).add(index);
                    raws.add(new Raw(data, index, title.isEmpty() ? null : title, caption, 1));
                }
                index++;
            }
        }
        Map<String, Integer> pagesBySha = new HashMap<>();
        slidesBySha.forEach((sha, slides) -> pagesBySha.put(sha, slides.size()));
        return finish(raws, pagesBySha, 0, maxFigures);
    }

    /** PPTX 正文和图注共用的页码标记 */
    public static String slideMarker(int slideNo) {
        return "【第 " + slideNo + " 页】";
    }

    /** 幻灯片标题：标题占位符；没有时取第一个文本框的第一行（很多 PPT 用文本框写标题）。都没有返回空字符串 */
    public static String slideTitle(XSLFSlide slide) {
        String title = slide.getTitle();
        if (title == null || title.isBlank()) {
            title = firstLine(slide.getShapes());
        }
        if (title == null) {
            return "";
        }
        title = title.strip().replaceAll("\\s+", " ");
        return title.length() > 80 ? title.substring(0, 80) : title;
    }

    private static String firstLine(List<XSLFShape> shapes) {
        for (XSLFShape shape : shapes) {
            if (shape instanceof XSLFGroupShape group) {
                String s = firstLine(group.getShapes());
                if (s != null) {
                    return s;
                }
            } else if (shape instanceof org.apache.poi.xslf.usermodel.XSLFTextShape ts && !isPptxChrome(ts)) {
                for (var p : ts.getTextParagraphs()) {
                    String line = p.getText() == null ? "" : p.getText().strip();
                    if (!line.isEmpty()) {
                        return line;
                    }
                }
            }
        }
        return null;
    }

    /** 页脚、页码、日期占位符：不当正文、不当标题 */
    public static boolean isPptxChrome(org.apache.poi.xslf.usermodel.XSLFTextShape shape) {
        try {
            var ph = shape.getPlaceholder();
            return ph == org.apache.poi.sl.usermodel.Placeholder.FOOTER
                    || ph == org.apache.poi.sl.usermodel.Placeholder.SLIDE_NUMBER
                    || ph == org.apache.poi.sl.usermodel.Placeholder.DATETIME;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void collectPictures(List<XSLFShape> shapes, List<byte[]> out) {
        for (XSLFShape shape : shapes) {
            if (shape instanceof XSLFPictureShape pic) {
                try {
                    if (pic.getPictureData() != null) {
                        out.add(pic.getPictureData().getData());
                    }
                } catch (Exception e) {
                    log.debug("读取幻灯片图片失败: {}", e.getMessage());
                }
            } else if (shape instanceof XSLFGroupShape group) {
                collectPictures(group.getShapes(), out);
            }
        }
    }

    // ==================== Markdown / HTML 的 zip 包（M1b） ====================

    private static Extraction fromZip(byte[] bytes, int maxFigures) throws IOException {
        ZipDocument zip = ZipDocument.read(bytes);
        if (!zip.hasMain()) {
            return Extraction.empty();
        }
        List<Raw> raws = new ArrayList<>();
        for (ZipDocument.Ref ref : zip.references()) {
            raws.add(new Raw(ref.data(), null, ref.section(), ref.caption(), 1));
        }
        return finish(raws, Map.of(), 0, maxFigures);
    }

    // ==================== PDF ====================

    /** 一页里画出来的一张图：位置用来和图注按从上到下的顺序配对 */
    private record Placed(PDImageXObject image, double top, double area) {
    }

    private static final class ImageCollector extends PDFStreamEngine {
        final List<Placed> placed = new ArrayList<>();

        ImageCollector() {
            addOperator(new Concatenate(this));
            addOperator(new DrawObject(this));
            addOperator(new SetGraphicsStateParameters(this));
            addOperator(new Save(this));
            addOperator(new Restore(this));
            addOperator(new SetMatrix(this));
        }

        @Override
        protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
            if ("Do".equals(operator.getName()) && !operands.isEmpty() && operands.get(0) instanceof COSName name) {
                PDXObject xobject = getResources() == null ? null : getResources().getXObject(name);
                if (xobject instanceof PDImageXObject image) {
                    Matrix ctm = getGraphicsState().getCurrentTransformationMatrix();
                    double w = Math.abs(ctm.getScalingFactorX());
                    double h = Math.abs(ctm.getScalingFactorY());
                    placed.add(new Placed(image, ctm.getTranslateY() + h, w * h));
                    return;
                }
                if (xobject instanceof PDFormXObject form) {
                    showForm(form);
                    return;
                }
            }
            super.processOperator(operator, operands);
        }
    }

    private static Extraction fromPdf(byte[] bytes, int maxFigures) throws IOException {
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            int pages = doc.getNumberOfPages();
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            List<Raw> raws = new ArrayList<>();
            Map<String, Integer> pagesBySha = new HashMap<>();
            int decorative = 0;
            for (int i = 0; i < pages; i++) {
                PDPage page = doc.getPage(i);
                ImageCollector collector = new ImageCollector();
                try {
                    collector.processPage(page);
                } catch (Exception e) {
                    log.debug("读取 PDF 第 {} 页图片失败: {}", i + 1, e.getMessage());
                    continue;
                }
                if (collector.placed.isEmpty()) {
                    continue;
                }
                stripper.setStartPage(i + 1);
                stripper.setEndPage(i + 1);
                String pageText = stripper.getText(doc);
                List<String> captions = pageText.lines().map(String::strip).filter(FigureExtractor::isCaption).toList();
                double pageArea = page.getMediaBox().getWidth() * page.getMediaBox().getHeight();
                int textChars = pageText.replaceAll("\\s+", "").length();
                List<Placed> kept = new ArrayList<>();
                for (Placed pl : collector.placed) {
                    // 封面图；铺满整页、上面还压着大段正文的背景图
                    if (i == 0 && pages >= 4 || pageArea > 0 && pl.area() > pageArea * 0.8 && textChars > 200) {
                        decorative++;
                        continue;
                    }
                    kept.add(pl);
                }
                kept.sort((a, b) -> Double.compare(b.top(), a.top()));
                boolean pairByOrder = !captions.isEmpty() && captions.size() == kept.size();
                for (int k = 0; k < kept.size(); k++) {
                    PDImageXObject image = kept.get(k).image();
                    byte[] data;
                    try {
                        BufferedImage bi = image.getImage();
                        data = bi == null ? null : encode(bi, "jpg".equalsIgnoreCase(image.getSuffix()) ? "jpg" : "png");
                    } catch (Exception e) {
                        data = null;
                    }
                    String caption = pairByOrder ? captions.get(k) : null;
                    raws.add(new Raw(data, i, null, caption, 1));
                    if (data != null) {
                        pagesBySha.merge(sha256(data) + "#" + i, 1, Integer::sum);
                    }
                }
            }
            Map<String, Integer> pageCount = new HashMap<>();
            for (String key : pagesBySha.keySet()) {
                pageCount.merge(key.substring(0, key.indexOf('#')), 1, Integer::sum);
            }
            return finish(raws, pageCount, decorative, maxFigures);
        }
    }

    // ==================== 公共：解码、过滤、去重 ====================

    private record Raw(byte[] data, Integer pageIndex, String section, String caption, int weight) {
    }

    /** @param pagesBySha 每张图出现在几页上（PDF），出现太多次的是装饰图 */
    private static Extraction finish(List<Raw> raws, Map<String, Integer> pagesBySha, int decorative, int maxFigures) {
        List<ExtractedFigure> out = new ArrayList<>();
        Map<String, Boolean> seenInDoc = new HashMap<>();
        int tooSmall = 0;
        int failed = 0;
        int overLimit = 0;
        for (Raw raw : raws) {
            if (raw.data() == null || raw.data().length == 0) {
                failed++;
                continue;
            }
            Normalized n = normalize(raw.data());
            if (n == null) {
                failed++;
                continue;
            }
            if (n.width() < MIN_SIDE || n.height() < MIN_SIDE || (long) n.width() * n.height() < MIN_AREA) {
                tooSmall++;
                continue;
            }
            String sha = sha256(n.bytes());
            String rawSha = sha256(raw.data());
            if (pagesBySha.getOrDefault(rawSha, 0) >= REPEATED_PAGES) {
                decorative++;
                continue;
            }
            // 同一文档里同一张图出现多次（Word 里重复粘贴）：只留第一次，图注取第一个非空的
            if (seenInDoc.containsKey(sha)) {
                continue;
            }
            seenInDoc.put(sha, true);
            if (out.size() >= maxFigures) {
                overLimit++;
                continue;
            }
            out.add(new ExtractedFigure(n.bytes(), n.mimeType(), n.width(), n.height(), raw.pageIndex(), raw.section(),
                    raw.caption() == null ? null : trimCaption(raw.caption()), sha));
        }
        return new Extraction(out, decorative, tooSmall, failed, overLimit);
    }

    private static String trimCaption(String caption) {
        String c = caption.strip().replaceAll("\\s+", " ");
        return c.length() > 200 ? c.substring(0, 200) : c;
    }

    record Normalized(byte[] bytes, String mimeType, int width, int height) {
    }

    /** 统一成浏览器都能显示的 PNG / JPEG：透明背景铺白，CMYK 等读不了的返回 null */
    static Normalized normalize(byte[] data) {
        try {
            String format = sniff(data);
            BufferedImage img = safeRead(data);
            if (img == null) {
                return null;
            }
            if ((long) img.getWidth() * img.getHeight() > MAX_PIXELS) {
                return null;
            }
            if (("png".equals(format) || "jpg".equals(format)) && (format.equals("png") || !img.getColorModel().hasAlpha())) {
                return new Normalized(data, "png".equals(format) ? "image/png" : "image/jpeg", img.getWidth(), img.getHeight());
            }
            // GIF 取第一帧、BMP / WEBP 等统一转 PNG
            return new Normalized(encode(img, "png"), "image/png", img.getWidth(), img.getHeight());
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    /** 直接上传的图片（M2b）：统一成 PNG / JPEG；读不了或太小返回空。不过滤装饰图，也不做重复判断 */
    public static ExtractedFigure normalizeUpload(byte[] data) {
        if (data == null || data.length == 0) {
            return null;
        }
        Normalized n = normalize(data);
        if (n == null || n.width() < MIN_SIDE || n.height() < MIN_SIDE) {
            return null;
        }
        return new ExtractedFigure(n.bytes(), n.mimeType(), n.width(), n.height(), null, null, null, sha256(n.bytes()));
    }

    /**
     * 先只读图片头里的宽高，超过 {@value #MAX_PIXELS} 像素就不解码：文件很小、像素很多的图（解压炸弹）
     * 直接解码会占满内存。读不了返回空。
     */
    static BufferedImage safeRead(byte[] data) throws IOException {
        try (javax.imageio.stream.ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            if (in == null) {
                return null;
            }
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                return null;
            }
            javax.imageio.ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels <= 0 || pixels > MAX_PIXELS) {
                    return null;
                }
                return reader.read(0);
            } finally {
                reader.dispose();
            }
        }
    }

    /** png / jpg / other */
    public static String sniffFormat(byte[] d) {
        return d == null ? "other" : sniff(d);
    }

    static String sniff(byte[] d) {
        if (d.length > 8 && (d[0] & 0xFF) == 0x89 && d[1] == 'P' && d[2] == 'N' && d[3] == 'G') {
            return "png";
        }
        if (d.length > 3 && (d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8) {
            return "jpg";
        }
        return "other";
    }

    static byte[] encode(BufferedImage img, String format) throws IOException {
        BufferedImage out = img;
        if ("jpg".equals(format) && (img.getColorModel().hasAlpha() || img.getType() != BufferedImage.TYPE_INT_RGB)) {
            out = flatten(img);
        } else if ("png".equals(format) && img.getColorModel().hasAlpha()) {
            out = flatten(img);
        }
        try (ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            if (!ImageIO.write(out, format, bos)) {
                throw new IOException("不支持的图片格式：" + format);
            }
            return bos.toByteArray();
        }
    }

    /** 透明部分铺白底，转成 RGB */
    static BufferedImage flatten(BufferedImage img) {
        BufferedImage rgb = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, img.getWidth(), img.getHeight());
        g.drawImage(img, 0, 0, null);
        g.dispose();
        return rgb;
    }

    /** 缩略图：长边 360 像素的 JPEG */
    public static byte[] thumbnail(byte[] data, int maxSide) {
        try {
            BufferedImage img = safeRead(data);
            if (img == null) {
                return null;
            }
            return encode(scale(img, maxSide), "jpg");
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    /** 发给识别模型前把长边缩到上限，统一成 JPEG（控制 token 和请求体大小） */
    public static byte[] forRecognition(byte[] data, int maxSide) {
        try {
            BufferedImage img = safeRead(data);
            if (img == null) {
                return data;
            }
            if (Math.max(img.getWidth(), img.getHeight()) <= maxSide && "jpg".equals(sniff(data))) {
                return data;
            }
            return encode(scale(img, maxSide), "jpg");
        } catch (Exception | OutOfMemoryError e) {
            return data;
        }
    }

    static BufferedImage scale(BufferedImage img, int maxSide) {
        int w = img.getWidth();
        int h = img.getHeight();
        double ratio = Math.min(1.0, (double) maxSide / Math.max(w, h));
        int nw = Math.max(1, (int) Math.round(w * ratio));
        int nh = Math.max(1, (int) Math.round(h * ratio));
        BufferedImage out = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, nw, nh);
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(img, 0, 0, nw, nh, null);
        g.dispose();
        return out;
    }

    public static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String ext(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
