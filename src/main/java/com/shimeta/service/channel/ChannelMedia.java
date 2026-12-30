package com.shimeta.service.channel;

import com.shimeta.config.OutboundUrlValidator;
import com.shimeta.service.figure.KnowledgeFigureService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * IM 渠道发图用到的公共处理：从回答里挑图、读出图片内容（本站上传、知识库签名图片、外网图片）、
 * 转成各平台都认的 JPG/PNG、拼 multipart 上传请求。
 */
@Component
public class ChannelMedia {

    private static final Logger log = LoggerFactory.getLogger(ChannelMedia.class);
    static final int MAX_IMAGES = 3;
    static final int MAX_VIDEOS = 3;
    static final int MAX_BYTES = 10 * 1024 * 1024;

    /** 读出来的一张图，mime 只会是 image/jpeg 或 image/png */
    public record Picture(byte[] bytes, String mime) {
        String filename() {
            return "image/png".equals(mime) ? "image.png" : "image.jpg";
        }

        String base64() {
            return Base64.getEncoder().encodeToString(bytes);
        }

        String md5() {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    record Multipart(String contentType, byte[] body) {
    }

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private KnowledgeFigureService figureService;
    private OutboundUrlValidator urlValidator = new OutboundUrlValidator(false);
    private Path uploadRoot = Path.of("uploads");

    @Autowired(required = false)
    public void setFigureService(KnowledgeFigureService figureService) {
        this.figureService = figureService;
    }

    @Autowired(required = false)
    public void setUrlValidator(OutboundUrlValidator urlValidator) {
        this.urlValidator = urlValidator;
    }

    void setUploadRoot(Path uploadRoot) {
        this.uploadRoot = uploadRoot;
    }

    /** 回答里的图片：FAQ 配图在前，图文参考图在后，去重后最多 3 张 */
    static List<String> imagesOf(Map<?, ?> data) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (data.get("images") instanceof List<?> list) {
            list.forEach(u -> add(out, u));
        }
        if (data.get("attachments") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    add(out, m.get("url"));
                }
            }
        }
        return out.stream().limit(MAX_IMAGES).toList();
    }

    static List<String> videosOf(Map<?, ?> data) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (data.get("videos") instanceof List<?> list) {
            list.forEach(u -> add(out, u));
        }
        return out.stream().limit(MAX_VIDEOS).toList();
    }

    private static void add(LinkedHashSet<String> out, Object url) {
        if (url != null && !url.toString().isBlank()) {
            out.add(url.toString().trim());
        }
    }

    static String absolute(String url, String base) {
        if (url.startsWith("http://") || url.startsWith("https://")) {
            return url;
        }
        return (base == null ? "" : base) + (url.startsWith("/") ? url : "/" + url);
    }

    static List<String> absolute(List<String> urls, String base) {
        return urls.stream().map(u -> absolute(u, base)).toList();
    }

    /** 在文字后面附上链接（视频、发不出去的图片） */
    static String withLinks(String text, String label, List<String> urls, String base) {
        if (urls == null || urls.isEmpty()) {
            return text;
        }
        StringBuilder sb = new StringBuilder(text == null ? "" : text);
        for (String url : urls) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(label).append('：').append(absolute(url, base));
        }
        return sb.toString();
    }

    public Optional<Picture> load(String url, String base) {
        try {
            String local = url;
            if (base != null && !base.isBlank() && url.startsWith(base + "/")) {
                local = url.substring(base.length());
            }
            byte[] bytes;
            if (local.startsWith("/uploads/")) {
                bytes = readUpload(local);
            } else if (local.startsWith("/figures/")) {
                bytes = readFigure(local);
            } else {
                bytes = download(url);
            }
            return bytes == null ? Optional.empty() : normalize(bytes);
        } catch (Exception e) {
            log.warn("渠道读取图片失败 {}: {}", url.split("\\?")[0], e.getMessage());
            return Optional.empty();
        }
    }

    private byte[] readUpload(String path) throws Exception {
        String relative = URLDecoder.decode(path.substring("/uploads/".length()).split("\\?")[0], StandardCharsets.UTF_8);
        Path root = uploadRoot.toAbsolutePath().normalize();
        Path file = root.resolve(relative).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file) || Files.size(file) > MAX_BYTES) {
            return null;
        }
        return Files.readAllBytes(file);
    }

    private byte[] readFigure(String path) {
        if (figureService == null) {
            return null;
        }
        var uri = UriComponentsBuilder.fromUriString(path).build();
        var segments = uri.getPathSegments();
        var query = uri.getQueryParams();
        String exp = query.getFirst("exp");
        if (segments.size() < 2 || exp == null) {
            return null;
        }
        String key = query.getFirst("k");
        return figureService.content(segments.get(1), false, Long.valueOf(exp),
                        key == null ? null : URLDecoder.decode(key, StandardCharsets.UTF_8), query.getFirst("sig"))
                .map(KnowledgeFigureService.FigureContent::bytes)
                .orElse(null);
    }

    /** 外网图片：不允许指向内网，不跟随跳转 */
    private byte[] download(String url) throws Exception {
        urlValidator.validate(url, "图片地址", false);
        HttpResponse<InputStream> resp = httpClient.send(
                HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = resp.body()) {
            if (resp.statusCode() != 200) {
                return null;
            }
            byte[] bytes = in.readNBytes(MAX_BYTES + 1);
            return bytes.length > MAX_BYTES ? null : bytes;
        }
    }

    /** JPG/PNG 原样用；GIF、BMP 转成 PNG；认不出的格式返回空，调用方改发链接 */
    static Optional<Picture> normalize(byte[] bytes) throws Exception {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            return Optional.empty();
        }
        if (bytes.length > 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8) {
            return Optional.of(new Picture(bytes, "image/jpeg"));
        }
        if (bytes.length > 8 && (bytes[0] & 0xff) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') {
            return Optional.of(new Picture(bytes, "image/png"));
        }
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
        if (image == null) {
            return Optional.empty();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.size() > MAX_BYTES ? Optional.empty() : Optional.of(new Picture(out.toByteArray(), "image/png"));
    }

    static Multipart multipart(Map<String, String> fields, String fileField, Picture picture) {
        String boundary = "----agentmatrix" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<String> parts = new ArrayList<>();
        fields.forEach((name, value) -> parts.add("--" + boundary + "\r\nContent-Disposition: form-data; name=\""
                + name + "\"\r\n\r\n" + value + "\r\n"));
        parts.add("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + fileField + "\"; filename=\""
                + picture.filename() + "\"\r\nContent-Type: " + picture.mime() + "\r\n\r\n");
        parts.forEach(p -> out.writeBytes(p.getBytes(StandardCharsets.UTF_8)));
        out.writeBytes(picture.bytes());
        out.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return new Multipart("multipart/form-data; boundary=" + boundary, out.toByteArray());
    }
}
