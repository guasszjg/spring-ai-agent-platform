package com.shimeta.service.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.shimeta.model.AgentConversation;
import com.shimeta.model.AgentPublishChannel;
import com.shimeta.model.AgentPublishChannel.ChannelType;
import com.shimeta.model.ApiResponse;
import com.shimeta.model.AppUser;
import com.shimeta.model.ChatResponse;
import com.shimeta.model.OpenApiChatRequest;
import com.shimeta.model.OpenApiKey;
import com.shimeta.repository.AgentConversationRepository;
import com.shimeta.repository.AgentPublishChannelRepository;
import com.shimeta.repository.UserRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.security.OpenApiContext;
import com.shimeta.security.ratelimit.RateLimiter;
import com.shimeta.service.OpenApiKeyService;
import com.shimeta.service.OpenChatService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 第三方发布渠道统一回调分发与执行引擎：
 * - 事件去重（5 分钟窗口防重放）
 * - 渠道状态 / 过期 / 日配额 / 总配额 / RPM 限流 / 群聊触发策略校验
 * - 复用 OpenChatService（完整享受护栏、知识库、FAQ、工具、上下文记忆、审计与用量统计）
 * - 支持飞书、钉钉、企业微信、微信公众号、微信个人号（桥接模式）五平台协议适配
 */
@Service
public class PublishChannelDispatchService {

    private static final Logger log = LoggerFactory.getLogger(PublishChannelDispatchService.class);
    private static final Pattern AT_MENTION_PREFIX = Pattern.compile("^(?:<@!?\\d+>\\s*|@_user_\\d+\\s+|@[^\\s\\u00a0]{1,40}[\\s\\u00a0]+)+");
    private static final int MAX_MESSAGE_CHARS = 4000;
    private static final long WECHAT_SYNC_WAIT_MS = 4200L;

    private final AgentPublishChannelRepository channelRepository;
    private final PublishChannelService channelService;
    private final OpenApiKeyService keyService;
    private final UserRepository userRepository;
    private final AgentConversationRepository conversationRepository;
    private final OpenChatService openChatService;
    private final RateLimiter rateLimiter;
    private final ObjectMapper objectMapper;
    private HttpClient httpClient;
    private final ExecutorService executor;

    /** 事件去重缓存：避免飞书/企微/公众号重试导致重复调用大模型 */
    private final Cache<String, Boolean> dedupCache = Caffeine.newBuilder()
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .maximumSize(50_000)
            .build();

    /** 第三方平台 AccessToken 缓存 */
    private final Cache<String, String> tokenCache = Caffeine.newBuilder()
            .expireAfterWrite(90, TimeUnit.MINUTES)
            .maximumSize(500)
            .build();

    public PublishChannelDispatchService(AgentPublishChannelRepository channelRepository,
                                         PublishChannelService channelService,
                                         OpenApiKeyService keyService,
                                         UserRepository userRepository,
                                         AgentConversationRepository conversationRepository,
                                         OpenChatService openChatService,
                                         RateLimiter rateLimiter,
                                         ObjectMapper objectMapper) {
        this.channelRepository = channelRepository;
        this.channelService = channelService;
        this.keyService = keyService;
        this.userRepository = userRepository;
        this.conversationRepository = conversationRepository;
        this.openChatService = openChatService;
        this.rateLimiter = rateLimiter;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    public record DispatchResult(
            boolean success,
            boolean ignored,
            String reply,
            String conversationId,
            long tokens,
            long latencyMs,
            String error,
            List<String> images,
            List<String> videos
    ) {
        DispatchResult(boolean success, boolean ignored, String reply, String conversationId, long tokens,
                       long latencyMs, String error) {
            this(success, ignored, reply, conversationId, tokens, latencyMs, error, List.of(), List.of());
        }
    }

    private ChannelMedia media = new ChannelMedia();
    private com.shimeta.config.PublicUrlResolver urlResolver;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setMedia(ChannelMedia media, com.shimeta.config.PublicUrlResolver urlResolver) {
        this.media = media;
        this.urlResolver = urlResolver;
    }

    void setHttpClient(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    /** 回调请求进来时用的地址：拼图片、视频链接用（配置了 app.public-base-url 时以配置为准） */
    private String publicBase(HttpServletRequest request) {
        return urlResolver == null ? "" : urlResolver.baseUrl(request);
    }

    private interface PictureSender {
        void send(ChannelMedia.Picture picture) throws Exception;
    }

    /** 文字发完后逐张发图；读不出或发不出的图改发链接，不影响文字 */
    private void sendImages(AgentPublishChannel ch, String platform, List<String> urls, String base,
                            PictureSender sender, Consumer<String> textSender) {
        List<String> failed = new ArrayList<>();
        for (String url : urls) {
            var picture = media.load(url, base);
            if (picture.isEmpty()) {
                failed.add(url);
                continue;
            }
            try {
                sender.send(picture.get());
            } catch (Exception e) {
                recordErrorSafe(ch.getId(), platform + "发送图片失败: " + e.getMessage());
                failed.add(url);
            }
        }
        if (!failed.isEmpty()) {
            textSender.accept(ChannelMedia.withLinks("", "图片", failed, base));
        }
    }

    private JsonNode send(HttpRequest.Builder builder) throws Exception {
        HttpResponse<String> resp = httpClient.send(builder.timeout(Duration.ofSeconds(20)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 200));
        }
        JsonNode node = objectMapper.readTree(hasText(resp.body()) ? resp.body() : "{}");
        int code = node.path("errcode").asInt(node.path("code").asInt(0));
        if (code != 0) {
            throw new IllegalStateException(code + " " + node.path("errmsg").asText(node.path("msg").asText(node.path("message").asText(""))));
        }
        return node;
    }

    private JsonNode postJson(String url, Object body, String... headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
        if (headers.length > 0) {
            builder.headers(headers);
        }
        return send(builder);
    }

    private JsonNode postFile(String url, Map<String, String> fields, String fileField,
                              ChannelMedia.Picture picture, String... headers) throws Exception {
        ChannelMedia.Multipart multipart = ChannelMedia.multipart(fields, fileField, picture);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", multipart.contentType())
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipart.body()));
        if (headers.length > 0) {
            builder.headers(headers);
        }
        return send(builder);
    }

    private static String required(JsonNode node, String field) {
        String value = node.path(field).asText("");
        if (!hasText(value)) {
            throw new IllegalStateException("返回里没有 " + field);
        }
        return value;
    }

    // ==================== 1. 飞书机器人 ====================

    public ResponseEntity<Map<String, Object>> handleFeishu(String code, String rawBody, HttpServletRequest request) {
        AgentPublishChannel ch = findChannel(code, ChannelType.FEISHU);
        if (ch == null) {
            return ResponseEntity.status(404).body(Map.of("code", 404, "msg", "channel_not_found"));
        }
        Map<String, String> config = channelService.readConfig(ch);
        Map<String, String> secrets = channelService.readSecrets(ch);
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            if (root.hasNonNull("encrypt")) {
                String plain = ChannelCryptoUtils.decryptFeishuEvent(secrets.get("encryptKey"), root.path("encrypt").asText());
                root = objectMapper.readTree(plain);
            }
            String expectedToken = secrets.get("verificationToken");
            String incomingToken = root.has("token") ? root.path("token").asText("")
                    : root.path("header").path("token").asText("");
            if (hasText(expectedToken) && !ChannelCryptoUtils.constantTimeEquals(expectedToken, incomingToken)) {
                recordErrorSafe(ch.getId(), "飞书 Verification Token 校验失败");
                return ResponseEntity.status(403).body(Map.of("code", 403, "msg", "invalid_token"));
            }
            if ("url_verification".equals(root.path("type").asText())) {
                return ResponseEntity.ok(Map.of("challenge", root.path("challenge").asText("")));
            }
            String eventType = root.path("header").path("event_type").asText("");
            if (!"im.message.receive_v1".equals(eventType)) {
                return ResponseEntity.ok(Map.of("code", 0, "msg", "ignored_event"));
            }
            String eventId = root.path("header").path("event_id").asText("");
            if (isDuplicate(ch.getId(), eventId)) {
                return ResponseEntity.ok(Map.of("code", 0, "msg", "duplicate"));
            }
            JsonNode event = root.path("event");
            JsonNode message = event.path("message");
            if (!"text".equalsIgnoreCase(message.path("message_type").asText())) {
                return ResponseEntity.ok(Map.of("code", 0, "msg", "non_text_ignored"));
            }
            String messageId = message.path("message_id").asText("");
            String chatId = message.path("chat_id").asText("");
            boolean isGroup = !"p2p".equalsIgnoreCase(message.path("chat_type").asText("p2p"));
            String senderId = event.path("sender").path("sender_id").path("open_id").asText("unknown");
            JsonNode contentJson = objectMapper.readTree(message.path("content").asText("{}"));
            String text = contentJson.path("text").asText("");
            boolean isAtBot = !isGroup || message.path("mentions").isArray() && message.path("mentions").size() > 0;
            String remoteIp = clientIp(request);
            String base = publicBase(request);

            executor.submit(() -> {
                DispatchResult res = invokeAgent(ch, "feishu:" + chatId + ":" + senderId, text, isGroup, isAtBot, false, remoteIp);
                if (!res.ignored() && hasText(res.reply()) && hasText(messageId)) {
                    deliverFeishu(ch, config, secrets, messageId, res, base);
                }
            });
            return ResponseEntity.ok(Map.of("code", 0, "msg", "ok"));
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "飞书回调异常: " + e.getMessage());
            log.warn("Feishu webhook error channel={}: {}", ch.getId(), e.getMessage());
            return ResponseEntity.badRequest().body(Map.of("code", 400, "msg", e.getMessage()));
        }
    }

    private void deliverFeishu(AgentPublishChannel ch, Map<String, String> config, Map<String, String> secrets,
                               String messageId, DispatchResult res, String base) {
        replyFeishuMessage(ch, config, secrets, messageId, ChannelMedia.withLinks(res.reply(), "视频", res.videos(), base));
        sendImages(ch, "飞书", res.images(), base, picture -> {
            String token = getFeishuTenantToken(ch.getId(), config.get("appId"), secrets.get("appSecret"));
            JsonNode uploaded = postFile("https://open.feishu.cn/open-apis/im/v1/images", Map.of("image_type", "message"),
                    "image", picture, "Authorization", "Bearer " + token);
            String imageKey = required(uploaded.path("data"), "image_key");
            postJson("https://open.feishu.cn/open-apis/im/v1/messages/" + messageId + "/reply",
                    Map.of("msg_type", "image", "content", objectMapper.writeValueAsString(Map.of("image_key", imageKey))),
                    "Authorization", "Bearer " + token);
        }, links -> replyFeishuMessage(ch, config, secrets, messageId, links));
    }

    private void replyFeishuMessage(AgentPublishChannel ch, Map<String, String> config, Map<String, String> secrets,
                                    String messageId, String replyText) {
        try {
            String token = getFeishuTenantToken(ch.getId(), config.get("appId"), secrets.get("appSecret"));
            String payload = objectMapper.writeValueAsString(Map.of(
                    "msg_type", "text",
                    "content", objectMapper.writeValueAsString(Map.of("text", replyText))
            ));
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://open.feishu.cn/open-apis/im/v1/messages/" + messageId + "/reply"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 300) {
                recordErrorSafe(ch.getId(), "飞书回复失败 HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 200));
            }
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "飞书发送回复失败: " + e.getMessage());
        }
    }

    private String getFeishuTenantToken(String channelId, String appId, String appSecret) throws Exception {
        String cacheKey = "feishu:" + channelId + ":" + appId;
        String cached = tokenCache.getIfPresent(cacheKey);
        if (cached != null) return cached;
        String body = objectMapper.writeValueAsString(Map.of("app_id", appId, "app_secret", appSecret));
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://open.feishu.cn/open-apis/auth/v3/tenant_access_token/internal"))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode root = objectMapper.readTree(resp.body());
        String token = root.path("tenant_access_token").asText("");
        if (!hasText(token)) {
            throw new IllegalStateException("获取飞书 tenant_access_token 失败: " + root.path("msg").asText());
        }
        tokenCache.put(cacheKey, token);
        return token;
    }

    // ==================== 2. 钉钉机器人 ====================

    public ResponseEntity<Map<String, Object>> handleDingTalk(String code, String timestamp, String sign,
                                                              String rawBody, HttpServletRequest request) {
        AgentPublishChannel ch = findChannel(code, ChannelType.DINGTALK);
        if (ch == null) {
            return ResponseEntity.status(404).body(Map.of("success", false, "message", "channel_not_found"));
        }
        Map<String, String> secrets = channelService.readSecrets(ch);
        String clientSecret = secrets.get("clientSecret");
        if (hasText(clientSecret) && !ChannelCryptoUtils.verifyDingTalkSign(clientSecret, timestamp, sign, System.currentTimeMillis())) {
            recordErrorSafe(ch.getId(), "钉钉回调签名校验失败");
            return ResponseEntity.status(403).body(Map.of("success", false, "message", "invalid_signature"));
        }
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            String msgId = root.path("msgId").asText("");
            if (isDuplicate(ch.getId(), msgId)) {
                return ResponseEntity.ok(Map.of("success", true, "message", "duplicate"));
            }
            String text = root.path("text").path("content").asText("");
            boolean isGroup = "2".equals(root.path("conversationType").asText("1"));
            String convId = root.path("conversationId").asText("default");
            String senderId = root.path("senderStaffId").asText(root.path("senderId").asText("user"));
            String sessionWebhook = root.path("sessionWebhook").asText("");
            String remoteIp = clientIp(request);

            String base = publicBase(request);
            // 钉钉企业机器人 Outgoing 仅在被 @ 时回调（或私聊），因此 isAtBot = true
            executor.submit(() -> {
                DispatchResult res = invokeAgent(ch, "dingtalk:" + convId + ":" + senderId, text, isGroup, true, false, remoteIp);
                if (!res.ignored() && hasText(res.reply()) && hasText(sessionWebhook)) {
                    replyDingTalkSessionWebhook(ch, sessionWebhook, ChannelMedia.withLinks(res.reply(), "视频", res.videos(), base));
                    // 钉钉机器人用 Markdown 带图，图片地址要钉钉能访问到
                    res.images().forEach(url -> replyDingTalkSessionWebhook(ch, sessionWebhook,
                            "![图片](" + ChannelMedia.absolute(url, base) + ")"));
                }
            });
            return ResponseEntity.ok(Map.of("msgtype", "empty"));
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "钉钉回调异常: " + e.getMessage());
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    private void replyDingTalkSessionWebhook(AgentPublishChannel ch, String sessionWebhook, String replyText) {
        try {
            URI uri = URI.create(sessionWebhook);
            if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) {
                return;
            }
            String body = objectMapper.writeValueAsString(Map.of(
                    "msgtype", "markdown",
                    "markdown", Map.of("title", ch.getName(), "text", replyText)
            ));
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 300) {
                recordErrorSafe(ch.getId(), "钉钉回复失败 HTTP " + resp.statusCode());
            }
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "钉钉发送回复失败: " + e.getMessage());
        }
    }

    // ==================== 3. 企业微信机器人 ====================

    public ResponseEntity<String> handleWeComVerify(String code, String msgSignature, String timestamp,
                                                    String nonce, String echostr) {
        AgentPublishChannel ch = findChannel(code, ChannelType.WECOM);
        if (ch == null) {
            return ResponseEntity.status(404).body("channel_not_found");
        }
        Map<String, String> config = channelService.readConfig(ch);
        Map<String, String> secrets = channelService.readSecrets(ch);
        String token = secrets.get("token");
        String aesKey = secrets.get("aesKey");
        String expectedSig = ChannelCryptoUtils.sha1Signature(token, timestamp, nonce, echostr);
        if (!ChannelCryptoUtils.constantTimeEquals(expectedSig, msgSignature)) {
            recordErrorSafe(ch.getId(), "企微 URL 验证签名失败");
            return ResponseEntity.status(403).body("invalid_signature");
        }
        try {
            ChannelCryptoUtils.WxDecrypted dec = ChannelCryptoUtils.decryptWeChatAes(aesKey, echostr, config.get("corpId"));
            return ResponseEntity.ok(dec.content());
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "企微 URL 解密失败: " + e.getMessage());
            return ResponseEntity.badRequest().body(e.getMessage());
        }
    }

    public ResponseEntity<String> handleWeComCallback(String code, String msgSignature, String timestamp,
                                                      String nonce, String rawBody, HttpServletRequest request) {
        AgentPublishChannel ch = findChannel(code, ChannelType.WECOM);
        if (ch == null) {
            return ResponseEntity.status(404).body("channel_not_found");
        }
        Map<String, String> config = channelService.readConfig(ch);
        Map<String, String> secrets = channelService.readSecrets(ch);
        String token = secrets.get("token");
        String aesKey = secrets.get("aesKey");
        try {
            String trimmed = rawBody == null ? "" : rawBody.trim();
            boolean isJson = trimmed.startsWith("{");
            String encrypted;
            if (isJson) {
                encrypted = objectMapper.readTree(trimmed).path("encrypt").asText("");
            } else {
                encrypted = ChannelCryptoUtils.parseFlatXml(trimmed).getOrDefault("Encrypt", "");
            }
            if (!hasText(encrypted)) {
                return ResponseEntity.badRequest().body("missing_encrypt");
            }
            String expectedSig = ChannelCryptoUtils.sha1Signature(token, timestamp, nonce, encrypted);
            if (!ChannelCryptoUtils.constantTimeEquals(expectedSig, msgSignature)) {
                recordErrorSafe(ch.getId(), "企微消息验签失败");
                return ResponseEntity.status(403).body("invalid_signature");
            }
            ChannelCryptoUtils.WxDecrypted dec = ChannelCryptoUtils.decryptWeChatAes(aesKey, encrypted, config.get("corpId"));
            String remoteIp = clientIp(request);

            // 兼容企微智能机器人 JSON 回调格式 与 企业微信自建应用 XML 回调格式
            if (dec.content().trim().startsWith("{")) {
                return handleWeComJsonPayload(ch, dec.content(), dec.receiveId(), token, aesKey, timestamp, nonce, remoteIp,
                        publicBase(request));
            }
            Map<String, String> xml = ChannelCryptoUtils.parseFlatXml(dec.content());
            String msgId = xml.getOrDefault("MsgId", "");
            if (isDuplicate(ch.getId(), msgId)) {
                return ResponseEntity.ok("success");
            }
            String msgType = xml.getOrDefault("MsgType", "");
            if (!"text".equalsIgnoreCase(msgType)) {
                return ResponseEntity.ok("success");
            }
            String fromUser = xml.getOrDefault("FromUserName", "wecom-user");
            String toUser = xml.getOrDefault("ToUserName", dec.receiveId());
            String content = xml.getOrDefault("Content", "");

            String base = publicBase(request);
            boolean canPush = hasText(config.get("corpId")) && hasText(config.get("agentId")) && hasText(secrets.get("corpSecret"));
            CompletableFuture<DispatchResult> future = CompletableFuture.supplyAsync(
                    () -> invokeAgent(ch, "wecom:" + fromUser, content, false, true, false, remoteIp), executor);
            try {
                DispatchResult res = future.get(WECHAT_SYNC_WAIT_MS, TimeUnit.MILLISECONDS);
                if (res.ignored() || !hasText(res.reply())) {
                    return ResponseEntity.ok("success");
                }
                String replyText = ChannelMedia.withLinks(res.reply(), "视频", res.videos(), base);
                if (!canPush) {
                    replyText = ChannelMedia.withLinks(replyText, "图片", res.images(), base);
                } else if (!res.images().isEmpty()) {
                    executor.submit(() -> pushWeComImages(ch, config, secrets, fromUser, res.images(), base));
                }
                String replyXml = ChannelCryptoUtils.buildWeChatTextReplyXml(fromUser, toUser, System.currentTimeMillis() / 1000, replyText);
                String encXml = ChannelCryptoUtils.buildWeChatEncryptedReplyXml(aesKey, token, dec.receiveId(), replyXml, timestamp, nonce);
                return ResponseEntity.ok().header("Content-Type", "application/xml; charset=UTF-8").body(encXml);
            } catch (java.util.concurrent.TimeoutException te) {
                // 超时则异步通过企微应用主动消息推送
                future.thenAccept(res -> {
                    if (!res.ignored() && hasText(res.reply())) {
                        pushWeComActiveMessage(ch, config, secrets, fromUser,
                                ChannelMedia.withLinks(res.reply(), "视频", res.videos(), base));
                        if (canPush) {
                            pushWeComImages(ch, config, secrets, fromUser, res.images(), base);
                        }
                    }
                });
                return ResponseEntity.ok("success");
            }
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "企微回调异常: " + e.getMessage());
            return ResponseEntity.badRequest().body(e.getMessage());
        }
    }

    private ResponseEntity<String> handleWeComJsonPayload(AgentPublishChannel ch, String jsonText, String receiveId,
                                                          String token, String aesKey, String timestamp, String nonce, String remoteIp,
                                                          String base) throws Exception {
        JsonNode node = objectMapper.readTree(jsonText);
        String msgId = node.path("msgid").asText("");
        if (isDuplicate(ch.getId(), msgId)) {
            return ResponseEntity.ok("success");
        }
        String text = node.path("text").path("content").asText("");
        String fromUser = node.path("from").path("userid").asText("wecom-user");
        boolean isGroup = "group".equalsIgnoreCase(node.path("chattype").asText("single"));
        DispatchResult res = invokeAgent(ch, "wecom-bot:" + node.path("chatid").asText(fromUser) + ":" + fromUser,
                text, isGroup, true, false, remoteIp);
        if (res.ignored() || !hasText(res.reply())) {
            return ResponseEntity.ok("success");
        }
        String plainReply = objectMapper.writeValueAsString(weComBotReply(res, base));
        String encrypted = ChannelCryptoUtils.encryptWeChatAes(aesKey, plainReply, receiveId);
        String sig = ChannelCryptoUtils.sha1Signature(token, timestamp, nonce, encrypted);
        String respJson = objectMapper.writeValueAsString(Map.of(
                "encrypt", encrypted,
                "msgsignature", sig,
                "timestamp", timestamp,
                "nonce", nonce
        ));
        return ResponseEntity.ok().header("Content-Type", "application/json; charset=UTF-8").body(respJson);
    }

    /** 智能机器人：没有图时回 Markdown；有图时回一次性结束的流式消息，图片放在 msg_item 里（官方唯一支持带图的被动回复） */
    private Map<String, Object> weComBotReply(DispatchResult res, String base) {
        String content = ChannelMedia.withLinks(res.reply(), "视频", res.videos(), base);
        List<Map<String, Object>> items = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (String url : res.images()) {
            var picture = media.load(url, base);
            if (picture.isEmpty()) {
                failed.add(url);
                continue;
            }
            items.add(Map.of("msgtype", "image",
                    "image", Map.of("base64", picture.get().base64(), "md5", picture.get().md5())));
        }
        content = ChannelMedia.withLinks(content, "图片", failed, base);
        if (items.isEmpty()) {
            return Map.of("msgtype", "markdown", "markdown", Map.of("content", content));
        }
        return Map.of("msgtype", "stream", "stream", Map.of(
                "id", UUID.randomUUID().toString().replace("-", ""),
                "finish", true,
                "content", content,
                "msg_item", items));
    }

    private void pushWeComImages(AgentPublishChannel ch, Map<String, String> config, Map<String, String> secrets,
                                 String toUser, List<String> images, String base) {
        sendImages(ch, "企业微信", images, base, picture -> {
            String token = getWeComToken(ch.getId(), config.get("corpId"), secrets.get("corpSecret"));
            String mediaId = required(postFile("https://qyapi.weixin.qq.com/cgi-bin/media/upload?access_token=" + token
                    + "&type=image", Map.of(), "media", picture), "media_id");
            postJson("https://qyapi.weixin.qq.com/cgi-bin/message/send?access_token=" + token,
                    Map.of("touser", toUser, "msgtype", "image",
                            "agentid", Integer.parseInt(config.get("agentId").trim()),
                            "image", Map.of("media_id", mediaId)));
        }, links -> pushWeComActiveMessage(ch, config, secrets, toUser, links));
    }

    private void pushWeComActiveMessage(AgentPublishChannel ch, Map<String, String> config, Map<String, String> secrets,
                                        String toUser, String content) {
        String corpId = config.get("corpId");
        String agentId = config.get("agentId");
        String corpSecret = secrets.get("corpSecret");
        if (!hasText(corpId) || !hasText(agentId) || !hasText(corpSecret)) {
            return;
        }
        try {
            String accessToken = getWeComToken(ch.getId(), corpId, corpSecret);
            String payload = objectMapper.writeValueAsString(Map.of(
                    "touser", toUser,
                    "msgtype", "text",
                    "agentid", Integer.parseInt(agentId.trim()),
                    "text", Map.of("content", content)
            ));
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://qyapi.weixin.qq.com/cgi-bin/message/send?access_token=" + accessToken))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "企微异步推送失败: " + e.getMessage());
        }
    }

    private String getWeComToken(String channelId, String corpId, String corpSecret) throws Exception {
        String key = "wecom:" + channelId + ":" + corpId;
        String cached = tokenCache.getIfPresent(key);
        if (cached != null) return cached;
        String url = "https://qyapi.weixin.qq.com/cgi-bin/gettoken?corpid="
                + URLEncoder.encode(corpId, StandardCharsets.UTF_8)
                + "&corpsecret=" + URLEncoder.encode(corpSecret, StandardCharsets.UTF_8);
        HttpResponse<String> resp = httpClient.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        String token = objectMapper.readTree(resp.body()).path("access_token").asText("");
        if (!hasText(token)) throw new IllegalStateException("获取企微 access_token 失败");
        tokenCache.put(key, token);
        return token;
    }

    // ==================== 4. 微信公众号 ====================

    public ResponseEntity<String> handleWeChatMpVerify(String code, String signature, String timestamp,
                                                       String nonce, String echostr) {
        AgentPublishChannel ch = findChannel(code, ChannelType.WECHAT_MP);
        if (ch == null) {
            return ResponseEntity.status(404).body("channel_not_found");
        }
        String token = channelService.readSecrets(ch).get("token");
        String expected = ChannelCryptoUtils.sha1Signature(token, timestamp, nonce);
        if (!ChannelCryptoUtils.constantTimeEquals(expected, signature)) {
            recordErrorSafe(ch.getId(), "微信公众号 URL 签名验证失败");
            return ResponseEntity.status(403).body("invalid_signature");
        }
        return ResponseEntity.ok(echostr == null ? "" : echostr);
    }

    public ResponseEntity<String> handleWeChatMpCallback(String code, String signature, String msgSignature,
                                                         String timestamp, String nonce, String encryptType,
                                                         String rawBody, HttpServletRequest request) {
        AgentPublishChannel ch = findChannel(code, ChannelType.WECHAT_MP);
        if (ch == null) {
            return ResponseEntity.status(404).body("channel_not_found");
        }
        Map<String, String> config = channelService.readConfig(ch);
        Map<String, String> secrets = channelService.readSecrets(ch);
        String token = secrets.get("token");
        String aesKey = secrets.get("aesKey");
        if (!ChannelCryptoUtils.constantTimeEquals(ChannelCryptoUtils.sha1Signature(token, timestamp, nonce), signature)) {
            recordErrorSafe(ch.getId(), "微信公众号消息签名校验失败");
            return ResponseEntity.status(403).body("invalid_signature");
        }
        try {
            Map<String, String> xml = ChannelCryptoUtils.parseFlatXml(rawBody);
            boolean encrypted = "aes".equalsIgnoreCase(encryptType) || xml.containsKey("Encrypt");
            if (encrypted) {
                String encText = xml.getOrDefault("Encrypt", "");
                String expectedMsgSig = ChannelCryptoUtils.sha1Signature(token, timestamp, nonce, encText);
                if (!ChannelCryptoUtils.constantTimeEquals(expectedMsgSig, msgSignature)) {
                    recordErrorSafe(ch.getId(), "微信公众号安全模式 msg_signature 校验失败");
                    return ResponseEntity.status(403).body("invalid_msg_signature");
                }
                ChannelCryptoUtils.WxDecrypted dec = ChannelCryptoUtils.decryptWeChatAes(aesKey, encText, config.get("appId"));
                xml = ChannelCryptoUtils.parseFlatXml(dec.content());
            }
            String fromUser = xml.getOrDefault("FromUserName", "wxmp-user");
            String toUser = xml.getOrDefault("ToUserName", "");
            String msgType = xml.getOrDefault("MsgType", "");
            String msgId = xml.getOrDefault("MsgId", "");
            if ("event".equalsIgnoreCase(msgType) && "subscribe".equalsIgnoreCase(xml.getOrDefault("Event", ""))) {
                if (hasText(ch.getWelcomeMessage())) {
                    return buildWeChatMpXmlResponse(fromUser, toUser, ch.getWelcomeMessage(), encrypted, aesKey, token, config.get("appId"), timestamp, nonce);
                }
                return ResponseEntity.ok("success");
            }
            if (!"text".equalsIgnoreCase(msgType) || isDuplicate(ch.getId(), msgId)) {
                return ResponseEntity.ok("success");
            }
            String content = xml.getOrDefault("Content", "");
            String remoteIp = clientIp(request);

            String base = publicBase(request);
            boolean canPush = hasText(config.get("appId")) && hasText(secrets.get("appSecret"));
            CompletableFuture<DispatchResult> future = CompletableFuture.supplyAsync(
                    () -> invokeAgent(ch, "wxmp:" + fromUser, content, false, true, false, remoteIp), executor);
            try {
                DispatchResult res = future.get(WECHAT_SYNC_WAIT_MS, TimeUnit.MILLISECONDS);
                if (res.ignored() || !hasText(res.reply())) {
                    return ResponseEntity.ok("success");
                }
                String replyText = ChannelMedia.withLinks(res.reply(), "视频", res.videos(), base);
                if (!canPush) {
                    replyText = ChannelMedia.withLinks(replyText, "图片", res.images(), base);
                } else if (!res.images().isEmpty()) {
                    executor.submit(() -> pushWeChatMpImages(ch, config, secrets, fromUser, res.images(), base));
                }
                return buildWeChatMpXmlResponse(fromUser, toUser, replyText, encrypted, aesKey, token, config.get("appId"), timestamp, nonce);
            } catch (java.util.concurrent.TimeoutException te) {
                // 超过微信 5 秒限制：先返回 success，后台完成后调用客服消息接口回推
                future.thenAccept(res -> {
                    if (!res.ignored() && hasText(res.reply())) {
                        pushWeChatMpCustomMessage(ch, config, secrets, fromUser,
                                ChannelMedia.withLinks(res.reply(), "视频", res.videos(), base));
                        if (canPush) {
                            pushWeChatMpImages(ch, config, secrets, fromUser, res.images(), base);
                        }
                    }
                });
                return ResponseEntity.ok("success");
            }
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "微信公众号回调异常: " + e.getMessage());
            return ResponseEntity.ok("success");
        }
    }

    private ResponseEntity<String> buildWeChatMpXmlResponse(String toUser, String fromUser, String content,
                                                            boolean encrypted, String aesKey, String token,
                                                            String appId, String timestamp, String nonce) {
        String plainXml = ChannelCryptoUtils.buildWeChatTextReplyXml(toUser, fromUser, System.currentTimeMillis() / 1000, content);
        String body = encrypted
                ? ChannelCryptoUtils.buildWeChatEncryptedReplyXml(aesKey, token, appId, plainXml, timestamp, nonce)
                : plainXml;
        return ResponseEntity.ok().header("Content-Type", "application/xml; charset=UTF-8").body(body);
    }

    private void pushWeChatMpImages(AgentPublishChannel ch, Map<String, String> config, Map<String, String> secrets,
                                    String openId, List<String> images, String base) {
        sendImages(ch, "公众号", images, base, picture -> {
            String token = getWeChatMpToken(ch.getId(), config.get("appId"), secrets.get("appSecret"));
            String mediaId = required(postFile("https://api.weixin.qq.com/cgi-bin/media/upload?access_token=" + token
                    + "&type=image", Map.of(), "media", picture), "media_id");
            postJson("https://api.weixin.qq.com/cgi-bin/message/custom/send?access_token=" + token,
                    Map.of("touser", openId, "msgtype", "image", "image", Map.of("media_id", mediaId)));
        }, links -> pushWeChatMpCustomMessage(ch, config, secrets, openId, links));
    }

    private void pushWeChatMpCustomMessage(AgentPublishChannel ch, Map<String, String> config, Map<String, String> secrets,
                                           String openId, String content) {
        String appId = config.get("appId");
        String appSecret = secrets.get("appSecret");
        if (!hasText(appId) || !hasText(appSecret)) return;
        try {
            String accessToken = getWeChatMpToken(ch.getId(), appId, appSecret);
            String payload = objectMapper.writeValueAsString(Map.of(
                    "touser", openId,
                    "msgtype", "text",
                    "text", Map.of("content", content)
            ));
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.weixin.qq.com/cgi-bin/message/custom/send?access_token=" + accessToken))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(payload))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode resNode = objectMapper.readTree(resp.body());
            if (resNode.path("errcode").asInt(0) != 0) {
                recordErrorSafe(ch.getId(), "公众号客服消息回推失败: " + resNode.path("errmsg").asText());
            }
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "公众号客服消息回推异常: " + e.getMessage());
        }
    }

    private String getWeChatMpToken(String channelId, String appId, String appSecret) throws Exception {
        String key = "wxmp:" + channelId + ":" + appId;
        String cached = tokenCache.getIfPresent(key);
        if (cached != null) return cached;
        String url = "https://api.weixin.qq.com/cgi-bin/token?grant_type=client_credential&appid="
                + URLEncoder.encode(appId, StandardCharsets.UTF_8)
                + "&secret=" + URLEncoder.encode(appSecret, StandardCharsets.UTF_8);
        HttpResponse<String> resp = httpClient.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        String token = objectMapper.readTree(resp.body()).path("access_token").asText("");
        if (!hasText(token)) throw new IllegalStateException("获取微信公众号 access_token 失败");
        tokenCache.put(key, token);
        return token;
    }

    // ==================== 5. 微信个人号（桥接 Webhook 模式） ====================

    public ResponseEntity<Map<String, Object>> handleWeChatPersonal(String code, String secretHeader, String authHeader,
                                                                    Map<String, Object> body, HttpServletRequest request) {
        AgentPublishChannel ch = findChannel(code, ChannelType.WECHAT_PERSONAL);
        if (ch == null) {
            return ResponseEntity.status(404).body(Map.of("success", false, "message", "channel_not_found"));
        }
        String expectedSecret = channelService.readSecrets(ch).get("bridgeSecret");
        String provided = hasText(secretHeader) ? secretHeader.trim() : extractBearer(authHeader);
        if (!hasText(expectedSecret) || !ChannelCryptoUtils.constantTimeEquals(expectedSecret, provided)) {
            recordErrorSafe(ch.getId(), "微信个人号桥接密钥校验失败");
            return ResponseEntity.status(401).body(Map.of("success", false, "message", "invalid_bridge_secret"));
        }
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "请求体不能为空"));
        }
        String messageId = str(body.get("messageId"));
        if (isDuplicate(ch.getId(), messageId)) {
            return ResponseEntity.ok(Map.of("success", true, "ignored", true, "reason", "duplicate"));
        }
        String content = str(body.get("content"));
        String senderId = firstNonBlank(str(body.get("senderId")), "wx-user");
        String roomId = str(body.get("roomId"));
        boolean isGroup = Boolean.TRUE.equals(body.get("isGroup")) || hasText(roomId);
        boolean isAtBot = Boolean.TRUE.equals(body.get("isAtBot")) || !isGroup;
        boolean resetConv = Boolean.TRUE.equals(body.get("resetConversation"));
        String sessionKey = isGroup ? ("wxp:" + roomId + ":" + senderId) : ("wxp:dm:" + senderId);

        DispatchResult res = invokeAgent(ch, sessionKey, content, isGroup, isAtBot, resetConv, clientIp(request));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", res.success());
        out.put("ignored", res.ignored());
        out.put("reply", res.reply());
        String base = publicBase(request);
        List<String> images = ChannelMedia.absolute(res.images(), base);
        List<String> videos = ChannelMedia.absolute(res.videos(), base);
        out.put("images", images);
        out.put("videos", videos);
        out.put("conversationId", res.conversationId());
        out.put("tokens", res.tokens());
        out.put("latencyMs", res.latencyMs());
        out.put("channelName", ch.getName());
        if (hasText(res.error())) {
            out.put("error", res.error());
        }

        // 如配置了桥接端异步回复地址，同时回推（适配 Gewechat / Wechaty 异步回调）
        String replyUrl = channelService.readConfig(ch).get("replyWebhookUrl");
        if (!res.ignored() && hasText(res.reply()) && hasText(replyUrl)) {
            executor.submit(() -> pushBridgeReply(ch, replyUrl, expectedSecret, body, res, images, videos));
        }
        return ResponseEntity.ok(out);
    }

    private void pushBridgeReply(AgentPublishChannel ch, String replyUrl, String secret,
                                 Map<String, Object> original, DispatchResult res,
                                 List<String> images, List<String> videos) {
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("channelId", ch.getId());
            payload.put("senderId", original.get("senderId"));
            payload.put("roomId", original.get("roomId"));
            payload.put("messageId", original.get("messageId"));
            payload.put("reply", res.reply());
            payload.put("images", images);
            payload.put("videos", videos);
            payload.put("conversationId", res.conversationId());
            HttpRequest req = HttpRequest.newBuilder(URI.create(replyUrl))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("X-Channel-Secret", secret)
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
                    .build();
            httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "桥接异步回推失败: " + e.getMessage());
        }
    }

    // ==================== 6. QQ 官方机器人（Webhook v2 · Ed25519） ====================

    public ResponseEntity<Map<String, Object>> handleQq(String code, String timestamp, String signature,
                                                        String rawBody, HttpServletRequest request) {
        AgentPublishChannel ch = findChannel(code, ChannelType.QQ);
        if (ch == null) {
            return ResponseEntity.status(404).body(Map.of("code", 404, "message", "channel_not_found"));
        }
        Map<String, String> config = channelService.readConfig(ch);
        Map<String, String> secrets = channelService.readSecrets(ch);
        String appSecret = secrets.get("appSecret");
        if (hasText(signature) && !ChannelCryptoUtils.verifyQqSignature(appSecret, timestamp, rawBody, signature)) {
            recordErrorSafe(ch.getId(), "QQ 机器人 Ed25519 回调签名校验失败");
            return ResponseEntity.status(401).body(Map.of("code", 401, "message", "invalid_signature"));
        }
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            int op = root.path("op").asInt(-1);
            // op=13: QQ 开放平台配置回调地址时的 Ed25519 握手挑战
            if (op == 13) {
                JsonNode d = root.path("d");
                String plainToken = d.path("plain_token").asText("");
                String eventTs = d.path("event_ts").asText("");
                String sig = ChannelCryptoUtils.signQqWebhook(appSecret, eventTs + plainToken);
                return ResponseEntity.ok(Map.of("plain_token", plainToken, "signature", sig));
            }
            // op=0: 消息事件分发
            if (op == 0) {
                String eventType = root.path("t").asText("");
                JsonNode d = root.path("d");
                String msgId = d.path("id").asText("");
                if (isDuplicate(ch.getId(), msgId)) {
                    return ResponseEntity.ok(Map.of("op", 12, "d", 0));
                }
                String content = d.path("content").asText("");
                String remoteIp = clientIp(request);
                String base = publicBase(request);

                if ("C2C_MESSAGE_CREATE".equals(eventType)) {
                    String openid = d.path("author").path("user_openid").asText("");
                    if (hasText(openid)) {
                        executor.submit(() -> {
                            DispatchResult res = invokeAgent(ch, "qq:c2c:" + openid, content, false, true, false, remoteIp);
                            if (!res.ignored() && hasText(res.reply())) {
                                deliverQqV2(ch, config, secrets, "/v2/users/" + openid, msgId, res, base);
                            }
                        });
                    }
                } else if ("GROUP_AT_MESSAGE_CREATE".equals(eventType)) {
                    String groupOpenid = d.path("group_openid").asText("");
                    String memberOpenid = d.path("author").path("member_openid").asText("member");
                    if (hasText(groupOpenid)) {
                        executor.submit(() -> {
                            DispatchResult res = invokeAgent(ch, "qq:group:" + groupOpenid + ":" + memberOpenid, content, true, true, false, remoteIp);
                            if (!res.ignored() && hasText(res.reply())) {
                                deliverQqV2(ch, config, secrets, "/v2/groups/" + groupOpenid, msgId, res, base);
                            }
                        });
                    }
                } else if ("AT_MESSAGE_CREATE".equals(eventType)) {
                    String channelId = d.path("channel_id").asText("");
                    String userId = d.path("author").path("id").asText("user");
                    if (hasText(channelId)) {
                        executor.submit(() -> {
                            DispatchResult res = invokeAgent(ch, "qq:guild:" + channelId + ":" + userId, content, true, true, false, remoteIp);
                            if (!res.ignored() && hasText(res.reply())) {
                                deliverQqChannel(ch, config, secrets, "/channels/" + channelId + "/messages", msgId, res, base);
                            }
                        });
                    }
                } else if ("DIRECT_MESSAGE_CREATE".equals(eventType)) {
                    String guildId = d.path("guild_id").asText("");
                    String userId = d.path("author").path("id").asText("user");
                    if (hasText(guildId)) {
                        executor.submit(() -> {
                            DispatchResult res = invokeAgent(ch, "qq:dm:" + guildId + ":" + userId, content, false, true, false, remoteIp);
                            if (!res.ignored() && hasText(res.reply())) {
                                deliverQqChannel(ch, config, secrets, "/dms/" + guildId + "/messages", msgId, res, base);
                            }
                        });
                    }
                }
            }
            // QQ Webhook HTTP ACK
            return ResponseEntity.ok(Map.of("op", 12, "d", 0));
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "QQ 回调异常: " + e.getMessage());
            return ResponseEntity.badRequest().body(Map.of("code", 400, "message", e.getMessage()));
        }
    }

    private static String qqHost(Map<String, String> config) {
        return "true".equalsIgnoreCase(config.get("sandbox"))
                ? "https://sandbox.api.sgroup.qq.com" : "https://api.sgroup.qq.com";
    }

    /** 群聊、单聊：先传文件拿 file_info，再发富媒体消息；同一条消息的多次回复要用递增的 msg_seq */
    private void deliverQqV2(AgentPublishChannel ch, Map<String, String> config, Map<String, String> secrets,
                             String target, String msgId, DispatchResult res, String base) {
        String messages = target + "/messages";
        replyQqV2Message(ch, config, secrets, messages, msgId, 1,
                ChannelMedia.withLinks(res.reply(), "视频", res.videos(), base));
        AtomicLong seq = new AtomicLong(1);
        sendImages(ch, "QQ ", res.images(), base, picture -> {
            String token = getQqAccessToken(ch.getId(), config.get("appId"), secrets.get("appSecret"));
            String[] headers = {"Authorization", "QQBot " + token, "X-Union-Appid", config.getOrDefault("appId", "")};
            JsonNode uploaded = postJson(qqHost(config) + target + "/files",
                    Map.of("file_type", 1, "file_data", picture.base64(), "srv_send_msg", false), headers);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("content", " ");
            body.put("msg_type", 7);
            body.put("media", Map.of("file_info", required(uploaded, "file_info")));
            if (hasText(msgId)) {
                body.put("msg_id", msgId);
                body.put("msg_seq", seq.incrementAndGet());
            }
            postJson(qqHost(config) + messages, body, headers);
        }, links -> replyQqV2Message(ch, config, secrets, messages, msgId, (int) seq.incrementAndGet(), links));
    }

    /** 频道、频道私信：直接用 file_image 字段传图 */
    private void deliverQqChannel(AgentPublishChannel ch, Map<String, String> config, Map<String, String> secrets,
                                  String path, String msgId, DispatchResult res, String base) {
        replyQqChannelMessage(ch, config, secrets, path, msgId,
                ChannelMedia.withLinks(res.reply(), "视频", res.videos(), base));
        sendImages(ch, "QQ 频道", res.images(), base, picture -> {
            String token = getQqAccessToken(ch.getId(), config.get("appId"), secrets.get("appSecret"));
            postFile(qqHost(config) + path, hasText(msgId) ? Map.of("msg_id", msgId) : Map.of(),
                    "file_image", picture, "Authorization", "QQBot " + token);
        }, links -> replyQqChannelMessage(ch, config, secrets, path, msgId, links));
    }

    private void replyQqV2Message(AgentPublishChannel ch, Map<String, String> config, Map<String, String> secrets,
                                  String path, String msgId, int msgSeq, String replyText) {
        try {
            String token = getQqAccessToken(ch.getId(), config.get("appId"), secrets.get("appSecret"));
            String apiHost = "true".equalsIgnoreCase(config.get("sandbox"))
                    ? "https://sandbox.api.sgroup.qq.com" : "https://api.sgroup.qq.com";
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("content", replyText);
            body.put("msg_type", 0);
            if (hasText(msgId)) {
                body.put("msg_id", msgId);
                body.put("msg_seq", msgSeq);
            }
            HttpRequest req = HttpRequest.newBuilder(URI.create(apiHost + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "QQBot " + token)
                    .header("X-Union-Appid", config.getOrDefault("appId", ""))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 300) {
                recordErrorSafe(ch.getId(), "QQ 回复消息失败 HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 200));
            }
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "QQ 发送回复异常: " + e.getMessage());
        }
    }

    private void replyQqChannelMessage(AgentPublishChannel ch, Map<String, String> config, Map<String, String> secrets,
                                       String path, String msgId, String replyText) {
        try {
            String token = getQqAccessToken(ch.getId(), config.get("appId"), secrets.get("appSecret"));
            String apiHost = "true".equalsIgnoreCase(config.get("sandbox"))
                    ? "https://sandbox.api.sgroup.qq.com" : "https://api.sgroup.qq.com";
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("content", replyText);
            if (hasText(msgId)) {
                body.put("msg_id", msgId);
            }
            HttpRequest req = HttpRequest.newBuilder(URI.create(apiHost + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "QQBot " + token)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() >= 300) {
                recordErrorSafe(ch.getId(), "QQ 频道回复失败 HTTP " + resp.statusCode() + ": " + truncate(resp.body(), 200));
            }
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), "QQ 频道发送回复异常: " + e.getMessage());
        }
    }

    private String getQqAccessToken(String channelId, String appId, String appSecret) throws Exception {
        String cacheKey = "qq:" + channelId + ":" + appId;
        String cached = tokenCache.getIfPresent(cacheKey);
        if (cached != null) return cached;
        String body = objectMapper.writeValueAsString(Map.of("appId", appId, "clientSecret", appSecret));
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://bots.qq.com/app/getAppAccessToken"))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode root = objectMapper.readTree(resp.body());
        String token = root.path("access_token").asText("");
        if (!hasText(token)) {
            throw new IllegalStateException("获取 QQ access_token 失败: " + root.path("message").asText());
        }
        tokenCache.put(cacheKey, token);
        return token;
    }

    // ==================== 统一调度执行核心 ====================

    private com.shimeta.service.OpenWorkflowService workflowService;
    private com.shimeta.service.share.WorkflowShareTargets workflowTargets;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWorkflows(com.shimeta.service.OpenWorkflowService workflowService,
                             com.shimeta.service.share.WorkflowShareTargets workflowTargets) {
        this.workflowService = workflowService;
        this.workflowTargets = workflowTargets;
    }

    private Object runWorkflow(OpenApiChatRequest request, java.util.function.LongConsumer tokens) {
        String target = request.getAgentId();
        return workflowService.send(com.shimeta.service.share.WorkflowShareTargets.workflowId(target),
                new com.shimeta.model.OpenWorkflowRequest(request.getMessage(),
                        workflowTargets.typedInputs(target, request.getInputs()), request.getConversationId(),
                        request.getEndUser(), "blocking"),
                null, tokens);
    }

    public DispatchResult invokeAgent(AgentPublishChannel ch, String externalSessionKey, String rawText,
                                      boolean isGroup, boolean isAtBot, boolean resetConversation, String remoteIp) {
        long start = System.currentTimeMillis();
        LocalDateTime now = LocalDateTime.now();
        LocalDate today = now.toLocalDate();

        String state = PublishChannelService.computeState(ch, now, today);
        if (!"ACTIVE".equals(state)) {
            String msg = switch (state) {
                case "EXPIRED" -> "当前发布渠道已过期";
                case "QUOTA_EXCEEDED" -> "当前发布渠道 Token 配额已用尽";
                default -> "当前发布渠道已停用";
            };
            recordErrorSafe(ch.getId(), msg);
            return new DispatchResult(false, false, fallbackOf(ch, msg), null, 0, elapsed(start), state);
        }

        String cleanedText = stripAtPrefix(rawText);
        if (cleanedText.isEmpty()) {
            if (hasText(ch.getWelcomeMessage())) {
                return new DispatchResult(true, false, ch.getWelcomeMessage(), null, 0, elapsed(start), null);
            }
            return new DispatchResult(true, true, null, null, 0, elapsed(start), null);
        }

        if (!shouldTrigger(ch, isGroup, isAtBot, cleanedText)) {
            return new DispatchResult(true, true, null, null, 0, elapsed(start), null);
        }

        if (cleanedText.length() > MAX_MESSAGE_CHARS) {
            cleanedText = cleanedText.substring(0, MAX_MESSAGE_CHARS);
        }

        // RPM 限流
        if (ch.getRpmLimit() != null && ch.getRpmLimit() > 0) {
            RateLimiter.Result limit = rateLimiter.tryConsume("channel:" + ch.getId(), 1, ch.getRpmLimit());
            if (!limit.allowed()) {
                recordErrorSafe(ch.getId(), "触发渠道 RPM 限流（" + ch.getRpmLimit() + "/分钟）");
                return new DispatchResult(false, false, fallbackOf(ch, "当前咨询人数较多，请稍后再试。"), null, 0, elapsed(start), "RATE_LIMITED");
            }
        }

        OpenApiKey key = keyService.findUsableManaged(ch.getApiKeyId()).orElse(null);
        if (key == null) {
            recordErrorSafe(ch.getId(), "渠道托管凭证已失效，请重新创建渠道");
            return new DispatchResult(false, false, fallbackOf(ch, "当前服务暂不可用，请联系管理员。"), null, 0, elapsed(start), "KEY_INVALID");
        }
        AppUser owner = userRepository.findById(key.getOwnerId()).orElse(null);
        if (owner == null) {
            recordErrorSafe(ch.getId(), "渠道所属开发者账号不可用");
            return new DispatchResult(false, false, fallbackOf(ch, "当前服务暂不可用，请联系管理员。"), null, 0, elapsed(start), "OWNER_INVALID");
        }

        String account = "ch:" + ch.getId() + ":" + externalSessionKey;
        if (account.length() > 120) {
            account = "ch:" + ch.getId() + ":" + OpenApiKeyService.sha256(externalSessionKey).substring(0, 24);
        }
        String convId = null;
        if (!resetConversation) {
            List<AgentConversation> recent = conversationRepository.findTop50ByAgentIdAndAccountOrderByUpdatedAtDesc(ch.getAgentId(), account);
            if (!recent.isEmpty()) {
                convId = recent.get(0).getId();
            }
        }

        OpenApiChatRequest chatReq = new OpenApiChatRequest();
        chatReq.setAgentId(ch.getAgentId());
        chatReq.setMessage(cleanedText);
        chatReq.setConversationId(convId);
        chatReq.setEndUser(account);
        chatReq.setResponseMode("blocking");
        Map<String, String> fixed = channelService.readFixedInputs(ch);
        if (!fixed.isEmpty()) {
            chatReq.setInputs(new LinkedHashMap<>(fixed));
        }

        AtomicLong usedTokens = new AtomicLong(0);
        OpenApiContext ctx = new OpenApiContext("ch-" + UUID.randomUUID().toString().substring(0, 12), key, owner, remoteIp);
        ctx.setEndUser(account);
        OpenApiContext.set(ctx);
        CurrentActor.set(ctx.asActor());
        try {
            Object rawResult = com.shimeta.service.share.WorkflowShareTargets.isWorkflow(ch.getAgentId())
                    && workflowService != null
                    ? runWorkflow(chatReq, usedTokens::set)
                    : openChatService.chat(chatReq, null, (ChatResponse r) -> {
                        if (r != null && r.getTokensUsed() != null && r.getTokensUsed() > 0) {
                            usedTokens.set(r.getTokensUsed());
                        }
                    });
            if (rawResult instanceof ResponseEntity<?> entity) {
                Object respBody = entity.getBody();
                if (entity.getStatusCode().is2xxSuccessful() && respBody instanceof ApiResponse<?> apiResp
                        && apiResp.getData() instanceof Map<?, ?> data) {
                    String reply = str(data.get("reply"));
                    String resultConvId = str(data.get("conversation_id"));
                    long tokens = usedTokens.get();
                    if (tokens == 0 && data.get("tokens_used") instanceof Number num) {
                        tokens = Math.max(0, num.longValue());
                    }
                    channelRepository.recordSuccessUsage(ch.getId(), tokens, today, LocalDateTime.now());
                    return new DispatchResult(true, false, reply, resultConvId, tokens, elapsed(start), null,
                            ChannelMedia.imagesOf(data), ChannelMedia.videosOf(data));
                }
                String errMsg = extractErrorMessage(respBody, "HTTP " + entity.getStatusCode().value());
                recordErrorSafe(ch.getId(), errMsg);
                return new DispatchResult(false, false, fallbackOf(ch, errMsg), convId, 0, elapsed(start), errMsg);
            }
            recordErrorSafe(ch.getId(), "未知响应类型");
            return new DispatchResult(false, false, fallbackOf(ch, "服务处理异常，请稍后再试。"), convId, 0, elapsed(start), "UNEXPECTED_RESPONSE");
        } catch (Exception e) {
            recordErrorSafe(ch.getId(), e.getMessage());
            return new DispatchResult(false, false, fallbackOf(ch, "服务暂时繁忙，请稍后再试。"), convId, 0, elapsed(start), e.getMessage());
        } finally {
            OpenApiContext.clear();
            CurrentActor.clear();
        }
    }

    static boolean shouldTrigger(AgentPublishChannel ch, boolean isGroup, boolean isAtBot, String text) {
        if (!isGroup) {
            return true;
        }
        String mode = ch.getTriggerMode() == null ? AgentPublishChannel.TRIGGER_AT_ONLY : ch.getTriggerMode();
        return switch (mode) {
            case AgentPublishChannel.TRIGGER_ALL -> true;
            case AgentPublishChannel.TRIGGER_KEYWORD -> {
                List<String> kws = ch.getTriggerKeywords();
                if (kws == null || kws.isEmpty()) {
                    yield isAtBot;
                }
                String lower = text.toLowerCase();
                yield isAtBot || kws.stream().anyMatch(k -> k != null && !k.isBlank() && lower.contains(k.trim().toLowerCase()));
            }
            default -> isAtBot;
        };
    }

    static String stripAtPrefix(String raw) {
        if (raw == null) return "";
        return AT_MENTION_PREFIX.matcher(raw.trim()).replaceFirst("").trim();
    }

    private AgentPublishChannel findChannel(String code, ChannelType expectedType) {
        if (!hasText(code)) return null;
        return channelRepository.findByCode(code.trim())
                .filter(c -> expectedType.name().equals(c.getChannelType()))
                .orElse(null);
    }

    private boolean isDuplicate(String channelId, String eventId) {
        if (!hasText(eventId)) return false;
        String key = channelId + ":" + eventId.trim();
        return dedupCache.asMap().putIfAbsent(key, Boolean.TRUE) != null;
    }

    private void recordErrorSafe(String channelId, String err) {
        try {
            channelRepository.recordError(channelId, truncate(err == null ? "未知错误" : err, 480), LocalDateTime.now());
        } catch (Exception ignored) {
        }
    }

    private static String fallbackOf(AgentPublishChannel ch, String defaultMsg) {
        return hasText(ch.getFallbackMessage()) ? ch.getFallbackMessage() : defaultMsg;
    }

    private static String extractErrorMessage(Object body, String fallback) {
        if (body instanceof ApiResponse<?> apiResp && hasText(apiResp.getMessage())) {
            return apiResp.getMessage();
        }
        if (body instanceof Map<?, ?> map) {
            Object msg = map.get("message");
            if (msg != null && !msg.toString().isBlank()) return msg.toString();
        }
        return fallback;
    }

    private static String extractBearer(String authHeader) {
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return authHeader.substring(7).trim();
        }
        return null;
    }

    private static String clientIp(HttpServletRequest req) {
        if (req == null) return "127.0.0.1";
        String xff = req.getHeader("X-Forwarded-For");
        if (hasText(xff)) return xff.split(",")[0].trim();
        return req.getRemoteAddr() == null ? "127.0.0.1" : req.getRemoteAddr();
    }

    private static long elapsed(long start) {
        return Math.max(0, System.currentTimeMillis() - start);
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    private static String firstNonBlank(String a, String b) {
        return hasText(a) ? a : b;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
