package com.shimeta.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * M4 多模态向量：把图片或文字变成同一个空间里的向量（同一个模型算出的图片向量和文字向量可以直接比）。
 * OpenAI 的 /embeddings 只收文字，传图片要按服务自己的格式：
 * <ul>
 *   <li>VLLM_CHAT：vLLM 的对话式向量接口（/v1/embeddings 带 messages，适合本地部署的 Qwen3-VL-Embedding 等）；</li>
 *   <li>DASHSCOPE_MM：阿里云百炼多模态向量接口（input.contents，返回 output.embeddings）；</li>
 *   <li>JINA：input 是对象数组（{"text"} / {"image"}），Jina 和兼容它的服务用。</li>
 * </ul>
 * 返回的向量都做了 L2 归一化，比较时直接点积。
 */
@Component
public class MultimodalEmbeddingClient {

    public static final String VLLM_CHAT = "VLLM_CHAT";
    public static final String DASHSCOPE_MM = "DASHSCOPE_MM";
    public static final String JINA = "JINA";
    public static final Set<String> FORMATS = Set.of(VLLM_CHAT, DASHSCOPE_MM, JINA);

    static final String DASHSCOPE_PATH = "/api/v1/services/embeddings/multimodal-embedding/multimodal-embedding";
    static final String DASHSCOPE_DEFAULT = "https://dashscope.aliyuncs.com" + DASHSCOPE_PATH;

    /** Qwen3-VL-Embedding 的任务说明：入库的图片用通用说明，用户问题用检索说明 */
    static final String DOC_INSTRUCTION = "Represent the user's input.";
    static final String QUERY_INSTRUCTION = "Retrieve images or text relevant to the user's query.";

    /** 一次调用要的东西：接口地址、密钥、请求头、模型、格式 */
    public record Target(String baseUrl, String apiKey, Map<String, String> headers, String model, String format) {
    }

    private final ObjectMapper mapper = new ObjectMapper();

    public static String normalizeFormat(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String f = raw.trim().toUpperCase(Locale.ROOT);
        if ("OPENAI".equals(f)) {
            return null;
        }
        if (!FORMATS.contains(f)) {
            throw new IllegalArgumentException("不认识的多模态请求格式：" + raw);
        }
        return f;
    }

    /** 实际请求的地址 */
    public static String endpoint(String baseUrl, String format) {
        if (DASHSCOPE_MM.equals(format)) {
            String b = baseUrl == null ? "" : baseUrl.trim();
            if (b.contains("multimodal-embedding")) {
                return b;
            }
            if (b.isEmpty()) {
                return DASHSCOPE_DEFAULT;
            }
            try {
                URI u = URI.create(b);
                if (u.getScheme() != null && u.getHost() != null) {
                    return u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + DASHSCOPE_PATH;
                }
            } catch (IllegalArgumentException ignored) {
                // 按默认地址
            }
            return DASHSCOPE_DEFAULT;
        }
        return EmbeddingConfigService.resolveEndpoint(baseUrl);
    }

    public float[] embedImage(Target t, byte[] image, String mimeType, Duration timeout) {
        String mime = mimeType == null ? "image/jpeg" : mimeType;
        String b64 = Base64.getEncoder().encodeToString(image);
        return call(t, body(t, null, "data:" + mime + ";base64," + b64, b64, false), timeout);
    }

    /** @param query true 时按「用户问题」说明编码（检索用）；false 是入库内容 */
    public float[] embedText(Target t, String text, boolean query, Duration timeout) {
        return call(t, body(t, text, null, null, query), timeout);
    }

    Map<String, Object> body(Target t, String text, String dataUri, String rawBase64, boolean query) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", t.model());
        String format = t.format() == null ? VLLM_CHAT : t.format();
        switch (format) {
            case DASHSCOPE_MM -> {
                Map<String, Object> item = text != null ? Map.of("text", text) : Map.of("image", dataUri);
                body.put("input", Map.of("contents", List.of(item)));
            }
            case JINA -> body.put("input", List.of(text != null ? Map.of("text", text) : Map.of("image", rawBase64)));
            default -> {
                List<Map<String, Object>> content = new ArrayList<>();
                if (dataUri != null) {
                    content.add(Map.of("type", "image_url", "image_url", Map.of("url", dataUri)));
                }
                content.add(Map.of("type", "text", "text", text == null ? "" : text));
                body.put("messages", List.of(
                        Map.of("role", "system", "content", List.of(Map.of("type", "text",
                                "text", query ? QUERY_INSTRUCTION : DOC_INSTRUCTION))),
                        Map.of("role", "user", "content", content),
                        Map.of("role", "assistant", "content", List.of(Map.of("type", "text", "text", "")))));
                body.put("encoding_format", "float");
                body.put("continue_final_message", true);
                body.put("add_special_tokens", true);
            }
        }
        return body;
    }

    private float[] call(Target t, Map<String, Object> body, Duration timeout) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(10));
        factory.setReadTimeout(timeout == null ? Duration.ofSeconds(60) : timeout);
        var spec = RestClient.builder().requestFactory(factory).build().post()
                .uri(endpoint(t.baseUrl(), t.format()))
                .contentType(MediaType.APPLICATION_JSON);
        if (t.apiKey() != null && !t.apiKey().isBlank()) {
            spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + t.apiKey());
        }
        if (t.headers() != null) {
            t.headers().forEach(spec::header);
        }
        String resp = spec.body(body).retrieve().body(String.class);
        return parse(resp, t.format());
    }

    float[] parse(String resp, String format) {
        if (resp == null || resp.isBlank()) {
            throw new IllegalStateException("向量接口返回为空");
        }
        JsonNode root;
        try {
            root = mapper.readTree(resp);
        } catch (Exception e) {
            throw new IllegalStateException("向量接口返回的不是 JSON: " + EmbeddingConfigService.abbreviate(resp));
        }
        JsonNode arr = DASHSCOPE_MM.equals(format)
                ? root.path("output").path("embeddings").path(0).path("embedding")
                : root.path("data").path(0).path("embedding");
        if (!arr.isArray() || arr.isEmpty()) {
            throw new IllegalStateException("向量接口返回错误: " + EmbeddingConfigService.businessError(root));
        }
        float[] v = new float[arr.size()];
        for (int i = 0; i < v.length; i++) {
            v[i] = (float) arr.get(i).asDouble();
        }
        return normalize(v);
    }

    public static float[] normalize(float[] v) {
        double sum = 0;
        for (float x : v) {
            sum += x * x;
        }
        if (sum <= 0) {
            return v;
        }
        float inv = (float) (1.0 / Math.sqrt(sum));
        float[] out = new float[v.length];
        for (int i = 0; i < v.length; i++) {
            out[i] = v[i] * inv;
        }
        return out;
    }

    public static double dot(float[] a, float[] b) {
        int n = Math.min(a.length, b.length);
        double s = 0;
        for (int i = 0; i < n; i++) {
            s += a[i] * b[i];
        }
        return s;
    }

    /**
     * 连通测试：一段文字、一张红色方块图各算一次向量，维度要一样；再看「红色方块」这句话和红图是否比和文字「表格」更像。
     */
    public Map<String, Object> probe(Target t) {
        long start = System.currentTimeMillis();
        try {
            float[] text = embedText(t, "一个红色的正方形", true, Duration.ofSeconds(30));
            float[] other = embedText(t, "季度销售表格", true, Duration.ofSeconds(30));
            float[] image = embedImage(t, redSquarePng(), "image/png", Duration.ofSeconds(30));
            long cost = System.currentTimeMillis() - start;
            if (text.length != image.length) {
                return Map.of("success", false, "message", "文字向量 " + text.length + " 维，图片向量 " + image.length
                        + " 维，维度不一样，不能放在一起比", "costMs", cost);
            }
            double match = dot(text, image);
            double mismatch = dot(other, image);
            String msg = String.format("连通正常！文字和图片都生成了 %d 维向量（耗时 %dms）。红图和「红色正方形」相似度 %.2f，和「销售表格」%.2f",
                    image.length, cost, match, mismatch);
            return Map.of("success", true, "message", msg, "dimension", image.length, "costMs", cost,
                    "imageMatch", match > mismatch);
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - start;
            String err = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (err.contains("401")) {
                err = "401 Unauthorized (API Key 无效或未授权)";
            } else if (err.contains("404")) {
                err = "404 Not Found (接口地址不正确：" + endpoint(t.baseUrl(), t.format()) + ")";
            }
            return Map.of("success", false, "message", "连通失败: " + err + " (耗时 " + cost + "ms)", "costMs", cost);
        }
    }

    static byte[] redSquarePng() {
        try {
            BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 64, 64);
            g.setColor(Color.RED);
            g.fillRect(12, 12, 40, 40);
            g.dispose();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(img, "png", out);
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("生成测试图片失败", e);
        }
    }
}
