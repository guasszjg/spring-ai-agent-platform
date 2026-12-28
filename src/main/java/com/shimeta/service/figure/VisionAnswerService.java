package com.shimeta.service.figure;

import com.shimeta.model.Agent;
import com.shimeta.model.ChatAttachment;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFigure;
import com.shimeta.rag.parser.FigureExtractor;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeFigureRepository;
import com.shimeta.service.LlmGatewayService;
import com.shimeta.storage.ObjectStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * 按需看图（M3）：问题要看图才答得出（位置、颜色、哪个按钮、图里指的是什么）时，
 * 把检索到的第一张原图和资料一起交给图片理解模型回答，代替这一轮的文字模型。
 * <ul>
 *   <li>智能体开了「按需看图」才会用，默认关；每天有次数上限，超过后只用文字回答；</li>
 *   <li>模型用「按用途设置默认模型 › 图片理解」；图片所在知识库没开「允许云端识图」时不发给云端模型；</li>
 *   <li>任何一步不满足或调用失败都返回空，照常用文字模型回答。</li>
 * </ul>
 * 每日次数记在内存里，按智能体和日期计，重启后从 0 开始。
 */
@Component
public class VisionAnswerService {

    private static final Logger log = LoggerFactory.getLogger(VisionAnswerService.class);

    public static final int DEFAULT_DAILY_LIMIT = 200;

    /** 需要看图才答得出的问法：位置、方向、颜色、外观、图里的东西 */
    static final Pattern NEEDS_IMAGE = Pattern.compile(
            "在哪|哪里|哪儿|位置|哪个按钮|哪一个按钮|按钮在|哪个图标|图标|颜色|什么色|红色|绿色|蓝色|黄色|"
                    + "左边|右边|左侧|右侧|左上|右上|左下|右下|上方|下方|顶部|底部|角落|箭头|指示灯|"
                    + "长什么样|什么样子|外观|图中|图里|图上|这张图|截图里|示意图|画面|屏幕上");

    static final String PROMPT_TAIL = """

            【附图】随问题附上一张资料里的原图%s。问题和图里的位置、颜色、按钮等有关时，请看图回答，
            说清楚在图的哪个位置、长什么样；图里看不出来就按上面的资料回答，不要编造。直接回答，不要提「附图」这两个字。""";

    public record Result(String content, int promptTokens, int completionTokens, String providerName, String model,
                         String figureId) {
    }

    /** 不看图的原因（给链路记录用）；used=true 时 reason 为空 */
    public record Decision(boolean use, String reason, ChatAttachment figure, LlmGatewayService.VisionRoute route) {
        static Decision skip(String reason) {
            return new Decision(false, reason, null, null);
        }
    }

    private final LlmGatewayService gateway;
    private final KnowledgeFigureRepository figureRepository;
    private final KnowledgeBaseRepository kbRepository;
    private final ObjectStorageService storage;
    private final int maxSide;
    private final Map<String, AtomicInteger> daily = new ConcurrentHashMap<>();

    public VisionAnswerService(LlmGatewayService gateway, KnowledgeFigureRepository figureRepository,
                               KnowledgeBaseRepository kbRepository, ObjectStorageService storage,
                               @Value("${app.figures.recognize-max-side:1568}") int maxSide) {
        this.gateway = gateway;
        this.figureRepository = figureRepository;
        this.kbRepository = kbRepository;
        this.storage = storage;
        this.maxSide = maxSide;
    }

    public static boolean needsImage(String question) {
        return question != null && NEEDS_IMAGE.matcher(question).find();
    }

    public static int dailyLimit(Agent agent) {
        return dailyLimit(agent, null);
    }

    /** limitDraft：调试页草稿里的次数，为空用智能体已发布的 */
    public static int dailyLimit(Agent agent, Integer limitDraft) {
        Integer n = limitDraft != null ? limitDraft : agent.getVisionDailyLimit();
        return n == null || n < 1 ? DEFAULT_DAILY_LIMIT : n;
    }

    /** 今天已用次数 */
    public int usedToday(String agentId) {
        AtomicInteger n = daily.get(key(agentId, LocalDate.now()));
        return n == null ? 0 : n.get();
    }

    /** 判断这一轮要不要看图；不看时 reason 说明原因（智能体没开时返回 null，不记链路） */
    public Decision decide(Agent agent, String question, List<ChatAttachment> figures) {
        return decide(agent, null, null, question, figures);
    }

    /** enabledDraft / limitDraft：调试页草稿（未发布），为空时用智能体已发布的设置 */
    public Decision decide(Agent agent, Boolean enabledDraft, Integer limitDraft, String question,
                           List<ChatAttachment> figures) {
        boolean enabled = agent != null && (enabledDraft != null ? enabledDraft : Boolean.TRUE.equals(agent.getVisionAnswer()));
        if (!enabled) {
            return null;
        }
        int limit = dailyLimit(agent, limitDraft);
        ChatAttachment figure = figures == null ? null : figures.stream()
                .filter(f -> ChatAttachment.KNOWLEDGE_FIGURE.equals(f.type()) && f.figureId() != null)
                .findFirst().orElse(null);
        if (figure == null) {
            return Decision.skip("这一轮没有检索到配图");
        }
        if (!needsImage(question)) {
            return Decision.skip("问题不像要看图才答得出");
        }
        if (usedToday(agent.getId()) >= limit) {
            return Decision.skip("今天看图次数已满（" + limit + " 次），只用文字回答");
        }
        LlmGatewayService.VisionRoute route;
        try {
            route = gateway.resolveVisionRoute().orElse(null);
        } catch (RuntimeException e) {
            route = null;
        }
        if (route == null) {
            return Decision.skip("没有设置图片理解模型（模型网关 › 按用途设置默认模型）");
        }
        KnowledgeBase kb = figure.knowledgeBaseId() == null ? null : kbRepository.findById(figure.knowledgeBaseId()).orElse(null);
        boolean cloudAllowed = kb != null && Boolean.TRUE.equals(kb.getCloudImageRecognitionAllowed());
        if (!cloudAllowed) {
            if (!LlmGatewayService.isLocalEndpoint(route.provider().getBaseUrl())) {
                return Decision.skip("图片理解模型是云端服务，图片所在知识库没有开启「允许云端识图」");
            }
            if (route.fallbackProvider() != null && !LlmGatewayService.isLocalEndpoint(route.fallbackProvider().getBaseUrl())) {
                route = new LlmGatewayService.VisionRoute(route.provider(), route.model(), null, null);
            }
        }
        return new Decision(true, null, figure, route);
    }

    /**
     * 看图回答：prompt 是这一轮完整的提示词（系统提示 + 资料 + 问题）。成功后计一次；失败抛异常，由调用方退回文字回答。
     */
    public Result answer(Agent agent, Decision decision, String prompt, int maxTokens, int timeoutMs) {
        KnowledgeFigure f = figureRepository.findById(decision.figure().figureId())
                .orElseThrow(() -> new IllegalStateException("图片已删除"));
        byte[] image;
        try (InputStream in = storage.getObject(f.getObjectKey())) {
            image = FigureExtractor.forRecognition(in.readAllBytes(), maxSide);
        } catch (Exception e) {
            throw new IllegalStateException("读取图片失败：" + e.getMessage(), e);
        }
        String mime = "jpg".equals(FigureExtractor.sniffFormat(image)) ? "image/jpeg" : "image/png";
        String dataUri = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(image);
        String caption = decision.figure().caption();
        String full = prompt + String.format(PROMPT_TAIL,
                caption == null || caption.isBlank() ? "" : "（图注：" + caption.strip() + "）");
        LlmGatewayService.Completion c = gateway.recognizeImage(decision.route(), full, dataUri,
                Math.max(256, maxTokens), timeoutMs);
        String content = stripThink(c.content());
        if (content == null || content.isBlank()) {
            throw new IllegalStateException("图片理解模型没有返回内容");
        }
        daily.computeIfAbsent(key(agent.getId(), LocalDate.now()), k -> new AtomicInteger()).incrementAndGet();
        pruneOldDays();
        log.info("按需看图 agent={} figure={} model={}", agent.getId(), f.getId(), c.model());
        return new Result(content, c.promptTokens(), c.completionTokens(), c.providerName(), c.model(), f.getId());
    }

    static String stripThink(String s) {
        if (s == null) {
            return null;
        }
        int i = s.lastIndexOf("</think>");
        return (i >= 0 ? s.substring(i + 8) : s).strip();
    }

    private void pruneOldDays() {
        String today = "|" + LocalDate.now();
        daily.keySet().removeIf(k -> !k.endsWith(today));
    }

    private static String key(String agentId, LocalDate day) {
        return agentId + "|" + day;
    }

    /** 测试用：直接加次数 */
    void addUsage(String agentId, int n) {
        daily.computeIfAbsent(key(agentId, LocalDate.now()), k -> new AtomicInteger()).addAndGet(n);
    }
}
