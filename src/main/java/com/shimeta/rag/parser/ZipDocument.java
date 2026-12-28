package com.shimeta.rag.parser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Markdown / HTML 文档加本地图片的 zip 包（M1b）：安全解压，找出主文档，按相对路径找图片。
 * <ul>
 *   <li>文件名先按 UTF-8 读，读不了再按 GB18030（Windows 自带压缩工具打的包）；</li>
 *   <li>阻止路径穿越（含 ".."、绝对路径、盘符）的条目；</li>
 *   <li>限制条目数、单个文件大小和解压后总大小（跳过的条目也计入，防止解压炸弹耗尽 CPU）；</li>
 *   <li>只收常见图片格式；外网图片地址（http、https、data:）不取，保持正文里原样显示为链接；</li>
 *   <li>正文按 BOM / UTF-8 / GB18030 自动识别编码，和直接上传 .md、.html 一致。</li>
 * </ul>
 */
final class ZipDocument {

    static final int MAX_ENTRIES = 1000;
    /** 解压后总字节数上限（含跳过的条目） */
    static final long MAX_TOTAL_BYTES = 150L * 1024 * 1024;
    static final long MAX_IMAGE_BYTES = 20L * 1024 * 1024;
    static final long MAX_DOC_BYTES = 10L * 1024 * 1024;
    /** 一个包最多处理几份 md / html，超出的不处理（在上传结果里提示） */
    static final int MAX_DOCUMENTS = 50;

    private static final Set<String> IMAGE_EXT = Set.of("png", "jpg", "jpeg", "gif", "webp", "bmp");
    private static final Set<String> MARKDOWN_EXT = Set.of("md", "markdown", "mdx");
    private static final Set<String> HTML_EXT = Set.of("html", "htm");
    private static final Pattern MD_HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*$");

    /** ![alt](path "title")，路径可以用 <> 包起来 */
    static final Pattern MD_IMAGE = Pattern.compile(
            "!\\[([^\\]\\n]*)]\\(\\s*<?([^)\\s>]+)>?(?:\\s+(?:\"[^\"]*\"|'[^']*'))?\\s*\\)");
    private static final Pattern GENERIC_ALT = Pattern.compile(
            "(?i)^(?:image|img|picture|photo|screenshot|图片|图像|截图|图)\\s*[-_]?\\d*$");

    /** 包太大、条目太多等：整包拒绝 */
    static final class LimitException extends IOException {
        LimitException(String message) {
            super(message);
        }
    }

    /** 主文档名（含目录）、类型（md / html）和解码后的正文；没有主文档时 mainName 为空 */
    private final String mainName;
    private final boolean html;
    private final String mainText;
    /** 包里一共有几份 md / html（只处理 mainName 这一份） */
    private final int documentCount;
    /** 规范化后的小写路径 → 图片内容 */
    private final Map<String, byte[]> images;

    /** 包里的全部文档（按目录深浅、名字排好），第一份就是本对象表示的主文档 */
    private final List<ZipDocument> documents;

    private ZipDocument(String mainName, boolean html, String mainText, int documentCount, Map<String, byte[]> images) {
        this(mainName, html, mainText, documentCount, images, null);
    }

    private ZipDocument(String mainName, boolean html, String mainText, int documentCount, Map<String, byte[]> images,
                        List<ZipDocument> documents) {
        this.mainName = mainName;
        this.html = html;
        this.mainText = mainText;
        this.documentCount = documentCount;
        this.images = images;
        this.documents = documents == null ? (mainName == null ? List.of() : List.of(this)) : documents;
    }

    /**
     * 包里的每一份文档（最多 {@link #MAX_DOCUMENTS} 份），各自按自己所在目录找图片。
     * 只有一份时就是本对象。
     */
    List<ZipDocument> documents() {
        return documents;
    }

    boolean hasMain() {
        return mainName != null && mainText != null;
    }

    boolean isHtml() {
        return html;
    }

    String mainName() {
        return mainName;
    }

    String mainText() {
        return mainText;
    }

    int documentCount() {
        return documentCount;
    }

    int imageCount() {
        return images.size();
    }

    static ZipDocument read(byte[] zipBytes) throws IOException {
        try {
            return read(zipBytes, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            // ZipInputStream 遇到不是 UTF-8 的文件名（没设 UTF-8 标志的中文名）会抛 IllegalArgumentException
            return read(zipBytes, Charset.forName("GB18030"));
        }
    }

    private static ZipDocument read(byte[] zipBytes, Charset names) throws IOException {
        Map<String, byte[]> images = new HashMap<>();
        // 名字 → {内容, 是否 HTML}
        Map<String, Object[]> found = new HashMap<>();
        int docs = 0;
        int entries = 0;
        long[] total = {0};
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), names)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (++entries > MAX_ENTRIES) {
                    throw new LimitException("压缩包里的文件太多（超过 " + MAX_ENTRIES + " 个）");
                }
                if (entry.isDirectory()) {
                    continue;
                }
                String name = safeName(entry.getName());
                String ext = name == null ? "" : ext(name);
                boolean isImage = IMAGE_EXT.contains(ext);
                boolean isMd = MARKDOWN_EXT.contains(ext);
                boolean isHtml = HTML_EXT.contains(ext);
                if (!isImage && !isMd && !isHtml) {
                    // 不要的条目也要读完才能到下一个条目：读的字节一样计入总量
                    drain(zis, total);
                    continue;
                }
                byte[] data = readLimited(zis, isImage ? MAX_IMAGE_BYTES : MAX_DOC_BYTES, total);
                if (data == null) {
                    continue; // 单个文件超限：跳过这个文件
                }
                if (isImage) {
                    images.put(name.toLowerCase(Locale.ROOT), data);
                } else {
                    docs++;
                    found.put(name, new Object[]{data, isHtml});
                }
            }
        }
        List<String> docNames = new ArrayList<>(found.keySet());
        docNames.sort((a, b) -> a.equals(b) ? 0 : better(a, b) ? -1 : 1);
        if (docNames.isEmpty()) {
            return new ZipDocument(null, false, null, 0, images);
        }
        List<ZipDocument> all = new ArrayList<>();
        for (String n : docNames.subList(0, Math.min(MAX_DOCUMENTS, docNames.size()))) {
            Object[] v = found.get(n);
            all.add(new ZipDocument(n, (Boolean) v[1], DocumentParsingService.decodeBestEffort((byte[]) v[0]), docs, images));
        }
        ZipDocument first = all.get(0);
        ZipDocument root = new ZipDocument(first.mainName, first.html, first.mainText, docs, images, all);
        all.set(0, root);
        return root;
    }

    /** 目录更浅的优先，同深度按名字 */
    private static boolean better(String a, String b) {
        int da = depth(a);
        int db = depth(b);
        return da != db ? da < db : a.compareToIgnoreCase(b) < 0;
    }

    private static int depth(String name) {
        int n = 0;
        for (int i = 0; i < name.length(); i++) {
            if (name.charAt(i) == '/') {
                n++;
            }
        }
        return n;
    }

    /** 条目名统一成 "/" 分隔的相对路径；含 ".."、绝对路径、盘符、空字节时返回空 */
    static String safeName(String raw) {
        if (raw == null || raw.isBlank() || raw.indexOf('\0') >= 0) {
            return null;
        }
        String n = raw.replace('\\', '/');
        if (n.startsWith("/") || n.matches("^[A-Za-z]:.*")) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (String p : n.split("/")) {
            if (p.isEmpty() || ".".equals(p)) {
                continue;
            }
            if ("..".equals(p)) {
                return null;
            }
            parts.add(p);
        }
        if (parts.isEmpty() || parts.get(0).equals("__MACOSX") || parts.get(parts.size() - 1).startsWith("._")) {
            return null;
        }
        return String.join("/", parts);
    }

    private static void count(long[] total, int n) throws LimitException {
        total[0] += n;
        if (total[0] > MAX_TOTAL_BYTES) {
            throw new LimitException("压缩包解压后太大（超过 " + (MAX_TOTAL_BYTES >> 20) + " MB）");
        }
    }

    private static void drain(ZipInputStream zis, long[] total) throws IOException {
        byte[] buf = new byte[8192];
        int r;
        while ((r = zis.read(buf)) > 0) {
            count(total, r);
        }
    }

    /** 读不超过 limit 字节；超过返回空（剩余内容照样读完并计入总量，让流继续往下走） */
    private static byte[] readLimited(ZipInputStream zis, long limit, long[] total) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long n = 0;
        int r;
        while ((r = zis.read(buf)) > 0) {
            count(total, r);
            n += r;
            if (n > limit) {
                drain(zis, total);
                return null;
            }
            bos.write(buf, 0, r);
        }
        return bos.toByteArray();
    }

    /** 外网、data: 等不在包里的地址 */
    static boolean isRemote(String src) {
        if (src == null) {
            return true;
        }
        String s = src.strip().toLowerCase(Locale.ROOT);
        return s.startsWith("http:") || s.startsWith("https:") || s.startsWith("//") || s.startsWith("data:")
                || s.startsWith("ftp:") || s.startsWith("file:");
    }

    /** 按主文档所在目录解析图片地址，找到返回图片内容，找不到（或是外网地址）返回空 */
    byte[] resolve(String src) {
        if (src == null || isRemote(src) || mainName == null) {
            return null;
        }
        String s = src.strip();
        int cut = s.indexOf('#');
        if (cut >= 0) {
            s = s.substring(0, cut);
        }
        cut = s.indexOf('?');
        if (cut >= 0) {
            s = s.substring(0, cut);
        }
        try {
            s = URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ignored) {
            // 保持原样
        }
        s = s.replace('\\', '/');
        String base = mainName.contains("/") ? mainName.substring(0, mainName.lastIndexOf('/') + 1) : "";
        String joined = s.startsWith("/") ? s.substring(1) : base + s;
        List<String> parts = new ArrayList<>();
        for (String p : joined.split("/")) {
            if (p.isEmpty() || ".".equals(p)) {
                continue;
            }
            if ("..".equals(p)) {
                if (parts.isEmpty()) {
                    return null; // 指到包外
                }
                parts.remove(parts.size() - 1);
                continue;
            }
            parts.add(p);
        }
        return images.get(String.join("/", parts).toLowerCase(Locale.ROOT));
    }

    /** alt 是否是有用的图注（不是 "image"、"图片1" 这类默认名，也不是文件名） */
    static boolean usefulAlt(String alt) {
        if (alt == null) {
            return false;
        }
        String a = alt.strip();
        if (a.length() < 2 || GENERIC_ALT.matcher(a).matches()) {
            return false;
        }
        return !a.matches("(?i).+\\.(png|jpe?g|gif|webp|bmp)$");
    }

    private static String ext(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 正文里的一处包内图片：图片内容、图注（可能为空）、所在章节 */
    record Ref(byte[] data, String caption, String section) {
    }

    /** 按出现顺序列出正文引用的包内图片（找不到的和外网的跳过） */
    List<Ref> references() {
        return html ? htmlRefs() : markdownRefs();
    }

    private String[] lines() {
        String text = mainText.startsWith("\uFEFF") ? mainText.substring(1) : mainText;
        return text.split("\\r?\\n", -1);
    }

    private static boolean isFence(String line) {
        String t = line.strip();
        return t.startsWith("```") || t.startsWith("~~~");
    }

    private List<Ref> markdownRefs() {
        List<Ref> out = new ArrayList<>();
        String[] lines = lines();
        String[] headings = new String[7];
        boolean fence = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (isFence(line)) {
                fence = !fence;
                continue;
            }
            if (fence) {
                continue;
            }
            Matcher h = MD_HEADING.matcher(line.strip());
            if (h.matches()) {
                int level = h.group(1).length();
                headings[level] = h.group(2);
                for (int l = level + 1; l < headings.length; l++) {
                    headings[l] = null;
                }
                continue;
            }
            Matcher m = MD_IMAGE.matcher(line);
            while (m.find()) {
                byte[] data = resolve(m.group(2));
                if (data == null) {
                    continue;
                }
                String caption = usefulAlt(m.group(1)) ? m.group(1).strip() : null;
                if (caption == null) {
                    caption = captionLine(lines, i + 1, 1);
                }
                if (caption == null) {
                    caption = captionLine(lines, i - 1, -1);
                }
                out.add(new Ref(data, caption, section(headings)));
            }
        }
        return out;
    }

    /** 从 start 起往 step 方向找第一个非空行，是「图 3-2 …」就当图注 */
    private static String captionLine(String[] lines, int start, int step) {
        for (int i = start; i >= 0 && i < lines.length; i += step) {
            String t = lines[i].strip();
            if (t.isEmpty()) {
                continue;
            }
            return FigureExtractor.isCaption(t) ? t : null;
        }
        return null;
    }

    private List<Ref> htmlRefs() {
        List<Ref> out = new ArrayList<>();
        org.jsoup.nodes.Document doc = org.jsoup.Jsoup.parse(mainText);
        String[] headings = new String[7];
        for (org.jsoup.nodes.Element el : doc.select("h1, h2, h3, h4, h5, h6, img")) {
            String tag = el.normalName();
            if (tag.length() == 2 && tag.charAt(0) == 'h') {
                int level = tag.charAt(1) - '0';
                String text = el.text().strip();
                if (!text.isEmpty()) {
                    headings[level] = text;
                    for (int l = level + 1; l < headings.length; l++) {
                        headings[l] = null;
                    }
                }
                continue;
            }
            byte[] data = resolve(el.attr("src"));
            if (data == null) {
                continue;
            }
            String caption = null;
            org.jsoup.nodes.Element figure = el.closest("figure");
            if (figure != null) {
                org.jsoup.nodes.Element fc = figure.selectFirst("figcaption");
                if (fc != null && !fc.text().isBlank()) {
                    caption = fc.text().strip();
                }
            }
            if (caption == null && usefulAlt(el.attr("alt"))) {
                caption = el.attr("alt").strip();
            }
            if (caption == null && usefulAlt(el.attr("title"))) {
                caption = el.attr("title").strip();
            }
            out.add(new Ref(data, caption, section(headings)));
        }
        return out;
    }

    /** HTML 正文：包内图片有用的 alt 写成一段文字放在图前（图已有 figcaption 的不加），其余解析不变 */
    byte[] htmlTextBytes() {
        org.jsoup.nodes.Document doc = org.jsoup.Jsoup.parse(mainText);
        for (org.jsoup.nodes.Element img : doc.select("img")) {
            if (resolve(img.attr("src")) == null || !usefulAlt(img.attr("alt"))) {
                continue;
            }
            org.jsoup.nodes.Element figure = img.closest("figure");
            if (figure != null && figure.selectFirst("figcaption") != null) {
                continue;
            }
            img.before(new org.jsoup.nodes.Element("p").text(img.attr("alt").strip()));
        }
        return doc.outerHtml().getBytes(StandardCharsets.UTF_8);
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

    /**
     * Markdown 正文：包内图片的语法换成它的图注文字（有用的 alt），没有就删掉；外网图片保持原样；
     * 代码块里的内容不动（和 {@link #references()} 一致）。这样图注留在正文里，图片能按图注关联到切片。
     */
    String markdownText() {
        String[] lines = lines();
        StringBuilder out = new StringBuilder();
        boolean fence = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (i > 0) {
                out.append('\n');
            }
            if (isFence(line)) {
                fence = !fence;
                out.append(line);
                continue;
            }
            if (fence) {
                out.append(line);
                continue;
            }
            Matcher m = MD_IMAGE.matcher(line);
            StringBuilder sb = new StringBuilder();
            while (m.find()) {
                String repl;
                if (resolve(m.group(2)) == null) {
                    repl = m.group(0);
                } else {
                    repl = usefulAlt(m.group(1)) ? "\n\n" + m.group(1).strip() + "\n\n" : "";
                }
                m.appendReplacement(sb, Matcher.quoteReplacement(repl));
            }
            m.appendTail(sb);
            out.append(sb);
        }
        return out.toString();
    }
}
