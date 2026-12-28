package com.shimeta.service.figure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.rag.parser.OcrService;
import com.shimeta.rag.parser.ResolvedOcrSettings;
import com.shimeta.service.LlmGatewayService;
import com.shimeta.service.OcrConfigService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/**
 * 图文知识库的图片识别方式：OCR、多模态模型（VLM），或先 OCR 再 VLM。
 * 云端识别（图片发给第三方）要知识库开了「允许云端识图」，否则只用本地模型 / 本地 OCR，不会静默回退到云端。
 */
@Component
public class FigureRecognizers {

    public static final String OCR = "OCR";
    public static final String VLM = "VLM";
    public static final String OCR_THEN_VLM = "OCR_THEN_VLM";

    /** 提示词版本：改了提示词就加一，已有图片可以「重新识别」 */
    public static final String VLM_PROMPT_VERSION = "v2";
    public static final String OCR_PROMPT_VERSION = "ocr1";

    static final String VLM_PROMPT = """
            请识别这张图片，只返回一个 JSON 对象，不要输出其他任何内容：
            {"text": "按从上到下、从左到右的顺序，完整抄写图中所有清晰可见的文字（包括页签、标题、所有按钮、菜单、选项、字段名、提示语、型号、数字和符号），不同区域用空格或换行隔开；不要只抄高亮选中项，不要省略未选中按钮的文字；看不清的不要猜；整张图完全没有文字才填空字符串", "description": "用一两句话客观描述画面内容，100 字以内；看不清的型号和参数不要写"}""";

    /** 一种识别方式：kind 是 OCR / VLM，model 用于缓存和显示 */
    public record Recognizer(String kind, String model, LlmGatewayService.VisionRoute route, boolean cloud) {
        public String promptVersion() {
            return VLM.equals(kind) ? VLM_PROMPT_VERSION : OCR_PROMPT_VERSION;
        }
    }

    /** 按知识库设置排好的识别方式；为空时 reason 说明为什么没有可用的 */
    public record Plan(List<Recognizer> recognizers, String reason) {
        public boolean available() {
            return !recognizers.isEmpty();
        }

        public Recognizer primary() {
            return recognizers.isEmpty() ? null : recognizers.get(0);
        }
    }

    public record Result(String text, String description, int tokens) {
    }

    private final LlmGatewayService gateway;
    private final OcrService ocrService;
    private final OcrConfigService ocrConfigService;
    private final ObjectMapper mapper = new ObjectMapper();

    public FigureRecognizers(LlmGatewayService gateway,
                             @Autowired(required = false) OcrService ocrService,
                             @Autowired(required = false) OcrConfigService ocrConfigService) {
        this.gateway = gateway;
        this.ocrService = ocrService;
        this.ocrConfigService = ocrConfigService;
    }

    public LlmGatewayService gateway() {
        return gateway;
    }

    public Plan plan(KnowledgeBase kb) {
        String mode = kb.getImageRecognition() == null ? "" : kb.getImageRecognition().trim().toUpperCase();
        boolean cloudAllowed = Boolean.TRUE.equals(kb.getCloudImageRecognitionAllowed());
        List<String> reasons = new ArrayList<>();
        Recognizer vlm = null;
        Recognizer ocr = null;
        if (!OCR.equals(mode)) {
            vlm = vlm(kb, cloudAllowed, reasons);
        }
        if (!VLM.equals(mode) && (OCR.equals(mode) || OCR_THEN_VLM.equals(mode) || vlm == null)) {
            ocr = ocr(cloudAllowed, reasons);
        }
        List<Recognizer> list = new ArrayList<>();
        if (OCR_THEN_VLM.equals(mode)) {
            if (ocr != null) {
                list.add(ocr);
            }
            if (vlm != null) {
                list.add(vlm);
            }
        } else if (vlm != null) {
            list.add(vlm);
        } else if (ocr != null) {
            list.add(ocr);
        }
        return new Plan(list, list.isEmpty() ? String.join("；", reasons) : null);
    }

    /** 视觉复核用的多模态模型：不管识别方式选的是什么，只要知识库的图片识别模型可用（并遵守云端授权）；没有时返回空 */
    public Recognizer reviewer(KnowledgeBase kb, List<String> reasons) {
        return vlm(kb, Boolean.TRUE.equals(kb.getCloudImageRecognitionAllowed()), reasons);
    }

    private Recognizer vlm(KnowledgeBase kb, boolean cloudAllowed, List<String> reasons) {
        Optional<LlmGatewayService.VisionRoute> route;
        try {
            route = gateway.resolveVisionRoute(kb.getImageRecognitionProviderId(), kb.getImageRecognitionModel());
        } catch (RuntimeException e) {
            route = Optional.empty();
        }
        if (route.isEmpty()) {
            reasons.add(kb.getImageRecognitionProviderId() == null || kb.getImageRecognitionProviderId().isBlank()
                    ? "没有设置图片识别模型（模型网关 › 按用途设置默认模型 › 图片识别）"
                    : "知识库选的图片识别模型不可用");
            return null;
        }
        LlmGatewayService.VisionRoute r = route.get();
        boolean cloud = !LlmGatewayService.isLocalEndpoint(r.provider().getBaseUrl());
        if (cloud && !cloudAllowed) {
            reasons.add("图片识别模型「" + r.model() + "」是云端服务，知识库没有开启「允许云端识图」");
            return null;
        }
        if (r.fallbackProvider() != null && !cloudAllowed && !LlmGatewayService.isLocalEndpoint(r.fallbackProvider().getBaseUrl())) {
            r = new LlmGatewayService.VisionRoute(r.provider(), r.model(), null, null);
        }
        return new Recognizer(VLM, r.provider().getName() + " / " + r.model(), r, cloud);
    }

    private Recognizer ocr(boolean cloudAllowed, List<String> reasons) {
        if (ocrService == null || !ocrService.isAvailable()) {
            reasons.add("没有可用的 OCR");
            return null;
        }
        ResolvedOcrSettings s = ocrConfigService == null ? null : ocrConfigService.resolve();
        boolean cloud = s != null && s.online() && !LlmGatewayService.isLocalEndpoint(s.endpoint());
        if (cloud && !cloudAllowed) {
            reasons.add("OCR 是云端服务，知识库没有开启「允许云端识图」");
            return null;
        }
        String model = s == null ? ocrService.getProviderName()
                : s.provider() + (s.modelName() == null || s.modelName().isBlank() ? "" : " / " + s.modelName());
        return new Recognizer(OCR, model, null, cloud);
    }

    /** 识别一张图（已缩放到识别尺寸的 JPEG / PNG）。失败抛 IllegalStateException */
    public Result recognize(Recognizer r, byte[] image, String mimeType) {
        if (OCR.equals(r.kind())) {
            OcrService.OcrResult res = ocrService.parseImage(image, "figure." + ("image/png".equals(mimeType) ? "png" : "jpg"));
            if (res == null || !res.success()) {
                throw new IllegalStateException("OCR 识别失败：" + (res == null ? "没有结果" : res.errorMessage()));
            }
            return new Result(res.text() == null ? "" : res.text().strip(), null, 0);
        }
        String dataUri = "data:" + (mimeType == null ? "image/jpeg" : mimeType) + ";base64,"
                + Base64.getEncoder().encodeToString(image);
        LlmGatewayService.Completion c = gateway.recognizeImage(r.route(), VLM_PROMPT, dataUri, 800, 90000);
        Result parsed = parseVlm(c.content());
        return new Result(parsed.text(), parsed.description(), c.promptTokens() + c.completionTokens());
    }

    /** 解析模型返回的 JSON；不是合法 JSON 或两个字段都不是字符串时记为识别失败，不把原始回复写进索引 */
    Result parseVlm(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("模型没有返回内容");
        }
        String s = raw.strip();
        int think = s.lastIndexOf("</think>");
        if (think >= 0) {
            s = s.substring(think + 8).strip();
        }
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalStateException("模型返回的不是 JSON");
        }
        try {
            JsonNode node = mapper.readTree(s.substring(start, end + 1));
            JsonNode text = node.get("text");
            JsonNode desc = node.get("description");
            if ((text == null || !text.isTextual()) && (desc == null || !desc.isTextual())) {
                throw new IllegalStateException("模型返回的 JSON 缺少 text / description");
            }
            String t = text != null && text.isTextual() ? text.asText().strip() : "";
            String d = desc != null && desc.isTextual() ? desc.asText().strip() : "";
            return new Result(cap(t, 2000), cap(d, 300), 0);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            // 小模型常把图里的引号原样写进字符串（"预览"&"设置"），JSON 不合法：按字段位置宽松取值
            java.util.regex.Matcher m = LOOSE_JSON.matcher(s.substring(start, end + 1));
            if (m.find()) {
                return new Result(cap(unescape(m.group(1)).strip(), 2000), cap(unescape(m.group(2)).strip(), 300), 0);
            }
            throw new IllegalStateException("模型返回的 JSON 无法解析");
        }
    }

    private static final java.util.regex.Pattern LOOSE_JSON = java.util.regex.Pattern.compile(
            "\\{\\s*\"text\"\\s*:\\s*\"(.*)\"\\s*,\\s*\"description\"\\s*:\\s*\"(.*)\"\\s*}", java.util.regex.Pattern.DOTALL);

    private static String unescape(String s) {
        return s.replace("\\n", "\n").replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static String cap(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
