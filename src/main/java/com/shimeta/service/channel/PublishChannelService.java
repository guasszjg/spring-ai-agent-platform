package com.shimeta.service.channel;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.PublicUrlResolver;
import com.shimeta.config.SecretCrypto;
import com.shimeta.model.Agent;
import com.shimeta.model.AgentPublishChannel;
import com.shimeta.model.AgentPublishChannel.ChannelType;
import com.shimeta.model.AgentStatus;
import com.shimeta.model.AppUser;
import com.shimeta.model.OpenApiKey;
import com.shimeta.model.PromptVariable;
import com.shimeta.repository.AgentPublishChannelRepository;
import com.shimeta.repository.AgentRepository;
import com.shimeta.repository.UserRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.service.AuditRecorder;
import com.shimeta.service.OpenApiKeyService;
import com.shimeta.service.ResourceAuthorizationService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 智能体第三方发布渠道管理服务：CRUD、托管凭据绑定、密钥加密保存、固定变量、连通性诊断与回调地址生成。
 */
@Service
public class PublishChannelService {

    static final int MAX_CHANNELS_PER_AGENT = 50;
    static final int DEFAULT_RPM_LIMIT = 60;
    static final int MAX_RPM_LIMIT = 1000;
    static final int MAX_FIXED_INPUTS = 20;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE = new TypeReference<>() {};

    private final AgentPublishChannelRepository channelRepository;
    private final AgentRepository agentRepository;
    private final UserRepository userRepository;
    private final ResourceAuthorizationService authorizationService;
    private final OpenApiKeyService keyService;
    private final AuditRecorder auditRecorder;
    private final SecretCrypto secretCrypto;
    private final PublicUrlResolver publicUrlResolver;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public PublishChannelService(AgentPublishChannelRepository channelRepository,
                                 AgentRepository agentRepository,
                                 UserRepository userRepository,
                                 ResourceAuthorizationService authorizationService,
                                 OpenApiKeyService keyService,
                                 AuditRecorder auditRecorder,
                                 SecretCrypto secretCrypto,
                                 PublicUrlResolver publicUrlResolver,
                                 ObjectMapper objectMapper) {
        this.channelRepository = channelRepository;
        this.agentRepository = agentRepository;
        this.userRepository = userRepository;
        this.authorizationService = authorizationService;
        this.keyService = keyService;
        this.auditRecorder = auditRecorder;
        this.secretCrypto = secretCrypto;
        this.publicUrlResolver = publicUrlResolver;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(6)).build();
    }

    public record ChannelRequest(
            String channelType,
            String name,
            Integer rpmLimit,
            Long maxTokens,
            Long dailyTokenQuota,
            LocalDateTime expiresAt,
            Boolean clearExpiresAt,
            String triggerMode,
            List<String> triggerKeywords,
            String welcomeMessage,
            String fallbackMessage,
            Map<String, String> fixedInputs,
            Map<String, String> config,
            Map<String, String> secrets
    ) {}

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String agentId, String channelType, CurrentActor actor, HttpServletRequest req) {
        Agent agent = requireViewableAgent(agentId, actor);
        List<AgentPublishChannel> list = (channelType != null && !channelType.isBlank())
                ? channelRepository.findByAgentIdAndChannelTypeOrderByCreatedAtDesc(agent.getId(), ChannelType.fromCode(channelType).name())
                : channelRepository.findByAgentIdOrderByCreatedAtDesc(agent.getId());
        String baseUrl = publicUrlResolver.baseUrl(req);
        return list.stream().map(c -> toView(c, baseUrl)).toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> summary(String agentId, CurrentActor actor) {
        Agent agent = requireViewableAgent(agentId, actor);
        List<AgentPublishChannel> all = channelRepository.findByAgentIdOrderByCreatedAtDesc(agent.getId());
        Map<ChannelType, Integer> counts = new EnumMap<>(ChannelType.class);
        Map<ChannelType, Integer> activeCounts = new EnumMap<>(ChannelType.class);
        for (ChannelType t : ChannelType.values()) {
            counts.put(t, 0);
            activeCounts.put(t, 0);
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDate today = now.toLocalDate();
        for (AgentPublishChannel c : all) {
            try {
                ChannelType t = ChannelType.fromCode(c.getChannelType());
                counts.put(t, counts.get(t) + 1);
                if ("ACTIVE".equals(computeState(c, now, today))) {
                    activeCounts.put(t, activeCounts.get(t) + 1);
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", all.size());
        Map<String, Integer> byType = new LinkedHashMap<>();
        Map<String, Integer> activeByType = new LinkedHashMap<>();
        for (ChannelType t : ChannelType.values()) {
            byType.put(t.name(), counts.get(t));
            activeByType.put(t.name(), activeCounts.get(t));
        }
        out.put("byType", byType);
        out.put("activeByType", activeByType);
        return out;
    }

    @Transactional
    public Map<String, Object> create(String agentId, ChannelRequest req, CurrentActor actor, HttpServletRequest httpReq) {
        Agent agent = requireManageableAgent(agentId, actor);
        if (channelRepository.countByAgentId(agent.getId()) >= MAX_CHANNELS_PER_AGENT) {
            throw new IllegalArgumentException("每个智能体最多创建 " + MAX_CHANNELS_PER_AGENT + " 个发布渠道");
        }
        ChannelType type = ChannelType.fromCode(req.channelType());
        String name = req.name() == null ? "" : req.name().trim();
        if (name.isEmpty() || name.length() > 100) {
            throw new IllegalArgumentException("请填写 1~100 字的渠道名称");
        }

        Map<String, String> cleanConfig = sanitizeMap(req.config());
        Map<String, String> cleanSecrets = sanitizeMap(req.secrets());
        if (type == ChannelType.WECHAT_PERSONAL && !hasText(cleanSecrets.get("bridgeSecret"))) {
            cleanSecrets.put("bridgeSecret", generateBridgeSecret());
        }
        validateChannelParams(type, cleanConfig, cleanSecrets, true);

        AgentPublishChannel ch = new AgentPublishChannel();
        ch.setId("ch-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        ch.setAgentId(agent.getId());
        ch.setChannelType(type.name());
        ch.setCode(generateCode());
        ch.setName(name);
        ch.setStatus(AgentPublishChannel.STATUS_ACTIVE);
        ch.setRpmLimit(normalizeRpm(req.rpmLimit(), DEFAULT_RPM_LIMIT));
        ch.setMaxTokens(normalizeQuota(req.maxTokens()));
        ch.setDailyTokenQuota(normalizeQuota(req.dailyTokenQuota()));
        ch.setExpiresAt(req.expiresAt());
        ch.setTriggerMode(normalizeTriggerMode(req.triggerMode()));
        ch.setTriggerKeywords(normalizeKeywords(req.triggerKeywords()));
        ch.setWelcomeMessage(trimToNull(req.welcomeMessage(), 2000));
        ch.setFallbackMessage(trimToNull(req.fallbackMessage(), 500));
        ch.setFixedInputs(fixedInputsJson(agent, req.fixedInputs()));
        ch.setConfigJson(writeJson(cleanConfig));
        ch.setSecretsCipher(secretCrypto.encrypt(writeJson(cleanSecrets)));
        ch.setCreatedBy(actor.getUserId());

        OpenApiKey key = createManagedKey(agent, ch, actor);
        ch.setApiKeyId(key.getId());
        channelRepository.save(ch);

        auditRecorder.record("publish_channel.create", "PUBLISH_CHANNEL", ch.getId(), "SUCCESS", null, "LOW",
                type.name() + " " + ch.getName());

        Map<String, Object> view = toView(ch, publicUrlResolver.baseUrl(httpReq));
        if (type == ChannelType.WECHAT_PERSONAL) {
            view.put("bridgeSecret", cleanSecrets.get("bridgeSecret"));
        }
        return view;
    }

    @Transactional
    public Map<String, Object> update(String agentId, String channelId, ChannelRequest req, CurrentActor actor, HttpServletRequest httpReq) {
        Agent agent = requireManageableAgent(agentId, actor);
        AgentPublishChannel ch = requireChannel(agent.getId(), channelId);
        ChannelType type = ChannelType.fromCode(ch.getChannelType());

        if (req.name() != null) {
            String name = req.name().trim();
            if (name.isEmpty() || name.length() > 100) {
                throw new IllegalArgumentException("请填写 1~100 字的渠道名称");
            }
            ch.setName(name);
        }
        if (req.rpmLimit() != null) {
            ch.setRpmLimit(normalizeRpm(req.rpmLimit(), null));
        }
        if (req.maxTokens() != null) {
            ch.setMaxTokens(normalizeQuota(req.maxTokens()));
        }
        if (req.dailyTokenQuota() != null) {
            ch.setDailyTokenQuota(normalizeQuota(req.dailyTokenQuota()));
        }
        if (Boolean.TRUE.equals(req.clearExpiresAt())) {
            ch.setExpiresAt(null);
        } else if (req.expiresAt() != null) {
            ch.setExpiresAt(req.expiresAt());
        }
        if (req.triggerMode() != null) {
            ch.setTriggerMode(normalizeTriggerMode(req.triggerMode()));
        }
        if (req.triggerKeywords() != null) {
            ch.setTriggerKeywords(normalizeKeywords(req.triggerKeywords()));
        }
        if (req.welcomeMessage() != null) {
            ch.setWelcomeMessage(trimToNull(req.welcomeMessage(), 2000));
        }
        if (req.fallbackMessage() != null) {
            ch.setFallbackMessage(trimToNull(req.fallbackMessage(), 500));
        }
        if (req.fixedInputs() != null) {
            ch.setFixedInputs(fixedInputsJson(agent, req.fixedInputs()));
        }

        Map<String, String> mergedConfig = new LinkedHashMap<>(readConfig(ch));
        if (req.config() != null) {
            req.config().forEach((k, v) -> {
                if (k == null || k.isBlank()) return;
                if (v == null || v.isBlank()) mergedConfig.remove(k.trim());
                else mergedConfig.put(k.trim(), v.trim());
            });
        }
        Map<String, String> mergedSecrets = new LinkedHashMap<>(readSecrets(ch));
        if (req.secrets() != null) {
            req.secrets().forEach((k, v) -> {
                if (k == null || k.isBlank()) return;
                if (v != null && !v.isBlank()) {
                    mergedSecrets.put(k.trim(), v.trim());
                }
            });
        }
        validateChannelParams(type, mergedConfig, mergedSecrets, false);
        ch.setConfigJson(writeJson(mergedConfig));
        ch.setSecretsCipher(secretCrypto.encrypt(writeJson(mergedSecrets)));
        ch.setLastError(null);
        ch.setLastErrorAt(null);
        channelRepository.save(ch);

        auditRecorder.record("publish_channel.update", "PUBLISH_CHANNEL", ch.getId(), "SUCCESS", null, "LOW",
                type.name() + " " + ch.getName());
        return toView(ch, publicUrlResolver.baseUrl(httpReq));
    }

    @Transactional
    public Map<String, Object> setEnabled(String agentId, String channelId, boolean enabled, CurrentActor actor, HttpServletRequest httpReq) {
        Agent agent = requireManageableAgent(agentId, actor);
        AgentPublishChannel ch = requireChannel(agent.getId(), channelId);
        ch.setStatus(enabled ? AgentPublishChannel.STATUS_ACTIVE : AgentPublishChannel.STATUS_DISABLED);
        channelRepository.save(ch);
        auditRecorder.record(enabled ? "publish_channel.enable" : "publish_channel.disable",
                "PUBLISH_CHANNEL", ch.getId(), "SUCCESS", null, "LOW", ch.getName());
        return toView(ch, publicUrlResolver.baseUrl(httpReq));
    }

    @Transactional
    public Map<String, Object> resetCode(String agentId, String channelId, CurrentActor actor, HttpServletRequest httpReq) {
        Agent agent = requireManageableAgent(agentId, actor);
        AgentPublishChannel ch = requireChannel(agent.getId(), channelId);
        ch.setCode(generateCode());
        if (ChannelType.WECHAT_PERSONAL.name().equals(ch.getChannelType())) {
            Map<String, String> secrets = new LinkedHashMap<>(readSecrets(ch));
            secrets.put("bridgeSecret", generateBridgeSecret());
            ch.setSecretsCipher(secretCrypto.encrypt(writeJson(secrets)));
        }
        channelRepository.save(ch);
        auditRecorder.record("publish_channel.reset_code", "PUBLISH_CHANNEL", ch.getId(), "SUCCESS", null, "MEDIUM", ch.getName());
        Map<String, Object> view = toView(ch, publicUrlResolver.baseUrl(httpReq));
        if (ChannelType.WECHAT_PERSONAL.name().equals(ch.getChannelType())) {
            view.put("bridgeSecret", readSecrets(ch).get("bridgeSecret"));
        }
        return view;
    }

    @Transactional
    public Map<String, Object> viewBridgeSecret(String agentId, String channelId, CurrentActor actor) {
        Agent agent = requireManageableAgent(agentId, actor);
        AgentPublishChannel ch = requireChannel(agent.getId(), channelId);
        if (!ChannelType.WECHAT_PERSONAL.name().equals(ch.getChannelType())) {
            throw new IllegalArgumentException("仅微信个人号桥接渠道支持查看桥接密钥");
        }
        String secret = readSecrets(ch).get("bridgeSecret");
        if (!hasText(secret)) {
            throw new IllegalArgumentException("当前渠道尚未生成桥接密钥，请先重置地址");
        }
        auditRecorder.record("publish_channel.view_secret", "PUBLISH_CHANNEL", ch.getId(), "SUCCESS", null, "MEDIUM", ch.getName());
        return Map.of("bridgeSecret", secret);
    }

    @Transactional
    public void delete(String agentId, String channelId, CurrentActor actor) {
        Agent agent = requireManageableAgent(agentId, actor);
        AgentPublishChannel ch = requireChannel(agent.getId(), channelId);
        keyService.revokeManaged(ch.getApiKeyId());
        channelRepository.delete(ch);
        auditRecorder.record("publish_channel.delete", "PUBLISH_CHANNEL", ch.getId(), "SUCCESS", null, "MEDIUM",
                ch.getChannelType() + " " + ch.getName());
    }

    /** 一键连通性测试：验证各平台真实 API 凭据或加密参数有效性 */
    @Transactional(readOnly = true)
    public Map<String, Object> testConnection(String agentId, String channelId, CurrentActor actor) {
        Agent agent = requireManageableAgent(agentId, actor);
        AgentPublishChannel ch = requireChannel(agent.getId(), channelId);
        ChannelType type = ChannelType.fromCode(ch.getChannelType());
        Map<String, String> config = readConfig(ch);
        Map<String, String> secrets = readSecrets(ch);
        long start = System.currentTimeMillis();
        try {
            Map<String, Object> result = switch (type) {
                case FEISHU -> testFeishu(config, secrets);
                case DINGTALK -> testDingTalk(config, secrets);
                case WECOM -> testWeCom(config, secrets);
                case WECHAT_MP -> testWeChatMp(config, secrets);
                case WECHAT_PERSONAL -> testWeChatPersonal(agent, ch, config, secrets);
                case QQ -> testQq(config, secrets);
            };
            result.put("latencyMs", System.currentTimeMillis() - start);
            return result;
        } catch (Exception e) {
            Map<String, Object> fail = new LinkedHashMap<>();
            fail.put("success", false);
            fail.put("message", "连通性测试异常: " + e.getMessage());
            fail.put("latencyMs", System.currentTimeMillis() - start);
            return fail;
        }
    }

    private Map<String, Object> testFeishu(Map<String, String> config, Map<String, String> secrets) throws Exception {
        String appId = config.get("appId");
        String appSecret = secrets.get("appSecret");
        if (!hasText(appId) || !hasText(appSecret)) {
            return failResult("请先填写飞书 App ID 和 App Secret");
        }
        String body = objectMapper.writeValueAsString(Map.of("app_id", appId, "app_secret", appSecret));
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://open.feishu.cn/open-apis/auth/v3/tenant_access_token/internal"))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode root = objectMapper.readTree(resp.body());
        if (resp.statusCode() == 200 && root.path("code").asInt(-1) == 0 && hasText(root.path("tenant_access_token").asText())) {
            int expire = root.path("expire").asInt(7200);
            return okResult("飞书凭据校验通过，已成功获取 tenant_access_token（有效期 " + expire + "s）");
        }
        String msg = root.path("msg").asText("HTTP " + resp.statusCode());
        return failResult("飞书鉴权失败（code=" + root.path("code").asInt(-1) + "）：" + msg);
    }

    private Map<String, Object> testDingTalk(Map<String, String> config, Map<String, String> secrets) throws Exception {
        String clientId = config.get("clientId");
        String clientSecret = secrets.get("clientSecret");
        if (!hasText(clientId) || !hasText(clientSecret)) {
            return failResult("请先填写钉钉 Client ID 和 Client Secret");
        }
        String body = objectMapper.writeValueAsString(Map.of("appKey", clientId, "appSecret", clientSecret));
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.dingtalk.com/v1.0/oauth2/accessToken"))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode root = objectMapper.readTree(resp.body());
        if (resp.statusCode() == 200 && hasText(root.path("accessToken").asText())) {
            int expire = root.path("expireIn").asInt(7200);
            return okResult("钉钉凭据校验通过，已成功获取 accessToken（有效期 " + expire + "s）");
        }
        String msg = root.path("message").asText(root.path("code").asText("HTTP " + resp.statusCode()));
        return failResult("钉钉鉴权失败：" + msg);
    }

    private Map<String, Object> testWeCom(Map<String, String> config, Map<String, String> secrets) throws Exception {
        String token = secrets.get("token");
        String aesKey = secrets.get("aesKey");
        if (!hasText(token) || !hasText(aesKey)) {
            return failResult("请先填写企微回调 Token 和 EncodingAESKey");
        }
        // 本地验证 AES 加解密回路
        String sample = "wecom-self-check-" + System.currentTimeMillis();
        String enc = ChannelCryptoUtils.encryptWeChatAes(aesKey, sample, config.getOrDefault("corpId", ""));
        ChannelCryptoUtils.WxDecrypted dec = ChannelCryptoUtils.decryptWeChatAes(aesKey, enc, config.getOrDefault("corpId", ""));
        if (!sample.equals(dec.content())) {
            return failResult("EncodingAESKey 加解密自检失败");
        }
        String corpId = config.get("corpId");
        String corpSecret = secrets.get("corpSecret");
        if (hasText(corpId) && hasText(corpSecret)) {
            String url = "https://qyapi.weixin.qq.com/cgi-bin/gettoken?corpid="
                    + URLEncoder.encode(corpId, StandardCharsets.UTF_8)
                    + "&corpsecret=" + URLEncoder.encode(corpSecret, StandardCharsets.UTF_8);
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8)).GET().build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode root = objectMapper.readTree(resp.body());
            if (resp.statusCode() == 200 && root.path("errcode").asInt(-1) == 0 && hasText(root.path("access_token").asText())) {
                return okResult("企微 Token/AESKey 自检通过，且已成功获取企业微信 access_token（支持主动推送）");
            }
            return failResult("企微 Token/AESKey 格式正确，但获取 access_token 失败：" + root.path("errmsg").asText("HTTP " + resp.statusCode()));
        }
        return okResult("企微回调 Token 与 43 位 EncodingAESKey 校验通过，请将回调地址填入企微后台完成 URL 验签");
    }

    private Map<String, Object> testWeChatMp(Map<String, String> config, Map<String, String> secrets) throws Exception {
        String appId = config.get("appId");
        String appSecret = secrets.get("appSecret");
        String aesKey = secrets.get("aesKey");
        if (hasText(aesKey)) {
            ChannelCryptoUtils.decodeWxAesKey(aesKey);
        }
        if (!hasText(appId) || !hasText(appSecret)) {
            return failResult("请先填写微信公众号 AppID 和 AppSecret");
        }
        String url = "https://api.weixin.qq.com/cgi-bin/token?grant_type=client_credential&appid="
                + URLEncoder.encode(appId, StandardCharsets.UTF_8)
                + "&secret=" + URLEncoder.encode(appSecret, StandardCharsets.UTF_8);
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8)).GET().build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode root = objectMapper.readTree(resp.body());
        if (resp.statusCode() == 200 && hasText(root.path("access_token").asText())) {
            int expire = root.path("expires_in").asInt(7200);
            return okResult("微信公众号凭据校验通过，已获取 access_token（有效期 " + expire + "s）"
                    + (hasText(aesKey) ? "，安全模式 AESKey 自检正常" : ""));
        }
        int errCode = root.path("errcode").asInt(-1);
        String errMsg = root.path("errmsg").asText("HTTP " + resp.statusCode());
        if (errCode == 40164) {
            return failResult("微信提示服务器出口 IP 不在公众号 IP 白名单中（errcode=40164），请先在微信公众平台添加本机出口 IP");
        }
        return failResult("微信公众号鉴权失败（errcode=" + errCode + "）：" + errMsg);
    }

    private Map<String, Object> testWeChatPersonal(Agent agent, AgentPublishChannel ch,
                                                   Map<String, String> config, Map<String, String> secrets) {
        if (!hasText(secrets.get("bridgeSecret"))) {
            return failResult("缺少桥接密钥，请先点击「重置回调地址」生成密钥");
        }
        if (!AgentStatus.RUNNING.equals(agent.getStatus())) {
            return failResult("当前智能体尚未发布运行（状态：" + agent.getStatus() + "），请先在编排页发布上线");
        }
        String replyUrl = config.get("replyWebhookUrl");
        if (hasText(replyUrl)) {
            try {
                URI uri = URI.create(replyUrl);
                if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
                    return failResult("异步回复推送地址必须以 http:// 或 https:// 开头");
                }
            } catch (Exception e) {
                return failResult("异步回复推送地址格式无效: " + e.getMessage());
            }
        }
        return okResult("微信个人号桥接通道就绪（智能体运行正常，桥接密钥有效），可直接在 Gewechat / Wechaty 桥接端接入回调地址");
    }

    private Map<String, Object> testQq(Map<String, String> config, Map<String, String> secrets) throws Exception {
        String appId = config.get("appId");
        String appSecret = secrets.get("appSecret");
        if (!hasText(appId) || !hasText(appSecret)) {
            return failResult("请先填写 QQ 机器人 AppID 和 AppSecret");
        }
        // 本地自检 Ed25519 签名能力
        ChannelCryptoUtils.signQqWebhook(appSecret, "self-check");
        String body = objectMapper.writeValueAsString(Map.of("appId", appId, "clientSecret", appSecret));
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://bots.qq.com/app/getAppAccessToken"))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        JsonNode root = objectMapper.readTree(resp.body());
        if (resp.statusCode() == 200 && hasText(root.path("access_token").asText())) {
            String expire = root.path("expires_in").asText("7200");
            return okResult("QQ 机器人凭据与 Ed25519 签名自检通过，已成功获取 access_token（有效期 " + expire + "s）");
        }
        String msg = root.path("message").asText(root.path("msg").asText("HTTP " + resp.statusCode()));
        return failResult("QQ 机器人鉴权失败：" + msg);
    }

    private static Map<String, Object> okResult(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", true);
        m.put("message", msg);
        return m;
    }

    private static Map<String, Object> failResult(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", false);
        m.put("message", msg);
        return m;
    }

    private void validateChannelParams(ChannelType type, Map<String, String> config, Map<String, String> secrets, boolean creating) {
        switch (type) {
            case FEISHU -> {
                if (!hasText(config.get("appId"))) throw new IllegalArgumentException("请填写飞书 App ID");
                if (creating && !hasText(secrets.get("appSecret"))) throw new IllegalArgumentException("请填写飞书 App Secret");
            }
            case DINGTALK -> {
                if (!hasText(config.get("clientId"))) throw new IllegalArgumentException("请填写钉钉 Client ID");
                if (creating && !hasText(secrets.get("clientSecret"))) throw new IllegalArgumentException("请填写钉钉 Client Secret");
            }
            case WECOM -> {
                if (creating && !hasText(secrets.get("token"))) throw new IllegalArgumentException("请填写企微回调 Token");
                if (creating && !hasText(secrets.get("aesKey"))) throw new IllegalArgumentException("请填写企微 EncodingAESKey");
                if (hasText(secrets.get("aesKey"))) {
                    ChannelCryptoUtils.decodeWxAesKey(secrets.get("aesKey"));
                }
            }
            case WECHAT_MP -> {
                if (!hasText(config.get("appId"))) throw new IllegalArgumentException("请填写微信公众号 App ID");
                if (creating && !hasText(secrets.get("appSecret"))) throw new IllegalArgumentException("请填写微信公众号 App Secret");
                if (creating && !hasText(secrets.get("token"))) throw new IllegalArgumentException("请填写微信公众号 Token");
                if (hasText(secrets.get("aesKey"))) {
                    ChannelCryptoUtils.decodeWxAesKey(secrets.get("aesKey"));
                }
            }
            case WECHAT_PERSONAL -> {
                String replyUrl = config.get("replyWebhookUrl");
                if (hasText(replyUrl)) {
                    URI uri = URI.create(replyUrl);
                    if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
                        throw new IllegalArgumentException("异步回复推送地址必须以 http:// 或 https:// 开头");
                    }
                }
            }
            case QQ -> {
                if (!hasText(config.get("appId"))) throw new IllegalArgumentException("请填写 QQ 机器人 AppID");
                if (creating && !hasText(secrets.get("appSecret"))) throw new IllegalArgumentException("请填写 QQ 机器人 AppSecret");
            }
        }
    }

    public Map<String, String> readConfig(AgentPublishChannel ch) {
        return readMap(ch == null ? null : ch.getConfigJson());
    }

    public Map<String, String> readSecrets(AgentPublishChannel ch) {
        if (ch == null || ch.getSecretsCipher() == null || ch.getSecretsCipher().isBlank()) {
            return Map.of();
        }
        try {
            String plain = secretCrypto.decrypt(ch.getSecretsCipher());
            return readMap(plain);
        } catch (Exception e) {
            return Map.of();
        }
    }

    public Map<String, String> readFixedInputs(AgentPublishChannel ch) {
        return readMap(ch == null ? null : ch.getFixedInputs());
    }

    private Map<String, String> readMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, String> m = objectMapper.readValue(json, STRING_MAP_TYPE);
            return m == null ? Map.of() : m;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String writeJson(Map<String, String> map) {
        try {
            return objectMapper.writeValueAsString(map == null ? Map.of() : map);
        } catch (Exception e) {
            throw new IllegalStateException("序列化渠道配置失败", e);
        }
    }

    public Map<String, Object> toView(AgentPublishChannel ch, String baseUrl) {
        ChannelType type = ChannelType.fromCode(ch.getChannelType());
        LocalDateTime now = LocalDateTime.now();
        LocalDate today = now.toLocalDate();
        Map<String, String> config = readConfig(ch);
        Map<String, String> secrets = readSecrets(ch);

        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", ch.getId());
        v.put("agentId", ch.getAgentId());
        v.put("channelType", type.name());
        v.put("channelLabel", type.label());
        v.put("code", ch.getCode());
        String relativePath = "/webhooks/channels/" + type.slug() + "/" + ch.getCode();
        v.put("callbackPath", relativePath);
        v.put("callbackUrl", hasText(baseUrl) ? baseUrl + relativePath : relativePath);
        v.put("name", ch.getName());
        v.put("status", ch.getStatus());
        v.put("state", computeState(ch, now, today));
        v.put("rpmLimit", ch.getRpmLimit());
        v.put("maxTokens", ch.getMaxTokens());
        v.put("dailyTokenQuota", ch.getDailyTokenQuota());
        v.put("expiresAt", ch.getExpiresAt());
        v.put("triggerMode", ch.getTriggerMode());
        v.put("triggerKeywords", ch.getTriggerKeywords() == null ? List.of() : ch.getTriggerKeywords());
        v.put("welcomeMessage", ch.getWelcomeMessage());
        v.put("fallbackMessage", ch.getFallbackMessage());
        v.put("fixedInputs", readFixedInputs(ch));
        v.put("config", config);

        Map<String, Boolean> secretFlags = new LinkedHashMap<>();
        for (String key : List.of("appSecret", "encryptKey", "verificationToken", "clientSecret", "token", "aesKey", "corpSecret", "bridgeSecret")) {
            if (hasText(secrets.get(key))) {
                secretFlags.put(key, true);
            }
        }
        v.put("configuredSecrets", secretFlags);
        v.put("messageCount", ch.getMessageCount());
        v.put("tokenCount", ch.getTokenCount());
        v.put("todayTokenUsed", ch.todayTokensUsed(today));
        v.put("lastUsedAt", ch.getLastUsedAt());
        v.put("lastError", ch.getLastError());
        v.put("lastErrorAt", ch.getLastErrorAt());
        v.put("createdAt", ch.getCreatedAt());
        v.put("updatedAt", ch.getUpdatedAt());
        return v;
    }

    public static String computeState(AgentPublishChannel ch, LocalDateTime now, LocalDate today) {
        if (!AgentPublishChannel.STATUS_ACTIVE.equals(ch.getStatus())) {
            return "DISABLED";
        }
        if (ch.isExpired(now)) {
            return "EXPIRED";
        }
        if (ch.totalTokensExhausted() || ch.dailyTokensExhausted(today)) {
            return "QUOTA_EXCEEDED";
        }
        return "ACTIVE";
    }

    private OpenApiKey createManagedKey(Agent agent, AgentPublishChannel ch, CurrentActor actor) {
        String effectiveOwner = agent.getOwnerId();
        if (!hasText(effectiveOwner) || userRepository.findById(effectiveOwner).isEmpty()) {
            effectiveOwner = actor.getUserId();
        }
        AppUser owner = userRepository.findById(effectiveOwner).orElse(null);
        String ownerId = owner != null ? owner.getId() : actor.getUserId();
        String keyName = "发布渠道「" + ch.getName() + "」";
        if (com.shimeta.service.share.WorkflowShareTargets.isWorkflow(agent.getId())) {
            return keyService.createManagedWorkflowKey(ownerId, actor.getUserId(), actor.getAuthVersion(),
                    com.shimeta.service.share.WorkflowShareTargets.workflowId(agent.getId()), keyName,
                    OpenApiKeyService.MANAGED_BY_PUBLISH_CHANNEL);
        }
        return keyService.createManagedChatKey(ownerId, actor.getUserId(), actor.getAuthVersion(),
                agent.getId(), keyName, OpenApiKeyService.MANAGED_BY_PUBLISH_CHANNEL);
    }

    private com.shimeta.service.share.WorkflowShareTargets workflowTargets;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWorkflowTargets(com.shimeta.service.share.WorkflowShareTargets workflowTargets) {
        this.workflowTargets = workflowTargets;
    }

    /** 渠道指向的智能体或工作流（agentId 为「wf:编号」时是工作流） */
    private java.util.Optional<Agent> findTarget(String id) {
        if (com.shimeta.service.share.WorkflowShareTargets.isWorkflow(id)) {
            return workflowTargets == null ? java.util.Optional.empty() : workflowTargets.find(id);
        }
        return agentRepository.findById(id);
    }

    /** 删掉工作流时一起删它的渠道；调用方已校验过权限 */
    @Transactional
    public void deleteAllFor(String targetId) {
        for (AgentPublishChannel ch : channelRepository.findByAgentIdOrderByCreatedAtDesc(targetId)) {
            keyService.revokeManaged(ch.getApiKeyId());
            channelRepository.delete(ch);
        }
    }

    private Agent requireViewableAgent(String agentId, CurrentActor actor) {
        if (actor == null) throw new IllegalStateException("请先登录");
        Agent agent = findTarget(agentId).orElseThrow(() -> new IllegalArgumentException("智能体不存在"));
        if (!authorizationService.canViewAgent(actor, agent)) {
            throw new IllegalStateException("无权查看该智能体的发布渠道");
        }
        return agent;
    }

    private Agent requireManageableAgent(String agentId, CurrentActor actor) {
        if (actor == null || actor.isViewer()) throw new IllegalStateException("无权管理发布渠道");
        Agent agent = findTarget(agentId).orElseThrow(() -> new IllegalArgumentException("智能体不存在"));
        if (!authorizationService.canManageAgent(actor, agent)) {
            throw new IllegalStateException("无权管理该智能体的发布渠道");
        }
        return agent;
    }

    private AgentPublishChannel requireChannel(String agentId, String channelId) {
        return channelRepository.findByIdAndAgentId(channelId, agentId)
                .orElseThrow(() -> new IllegalArgumentException("发布渠道不存在"));
    }

    private static Map<String, String> sanitizeMap(Map<String, String> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null) return out;
        raw.forEach((k, v) -> {
            if (k != null && !k.isBlank() && v != null && !v.isBlank()) {
                out.put(k.trim(), v.trim());
            }
        });
        return out;
    }

    private static Integer normalizeRpm(Integer rpm, Integer defaultValue) {
        if (rpm == null) return defaultValue;
        if (rpm <= 0) return null;
        return Math.min(rpm, MAX_RPM_LIMIT);
    }

    private static Long normalizeQuota(Long quota) {
        if (quota == null || quota <= 0) return null;
        return quota;
    }

    private static String normalizeTriggerMode(String mode) {
        if (mode == null || mode.isBlank()) return AgentPublishChannel.TRIGGER_AT_ONLY;
        String m = mode.trim().toUpperCase(Locale.ROOT);
        if (AgentPublishChannel.TRIGGER_ALL.equals(m) || AgentPublishChannel.TRIGGER_KEYWORD.equals(m)) {
            return m;
        }
        return AgentPublishChannel.TRIGGER_AT_ONLY;
    }

    private static List<String> normalizeKeywords(List<String> raw) {
        if (raw == null || raw.isEmpty()) return new ArrayList<>();
        return raw.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .distinct()
                .limit(20)
                .toList();
    }

    private String fixedInputsJson(Agent agent, Map<String, String> raw) {
        if (raw == null || raw.isEmpty()) return null;
        Map<String, PromptVariable> defined = new LinkedHashMap<>();
        if (agent.getPromptVariables() != null) {
            agent.getPromptVariables().forEach(v -> {
                if (v != null && v.getKey() != null) defined.put(v.getKey(), v);
            });
        }
        Map<String, String> clean = new LinkedHashMap<>();
        raw.forEach((k, v) -> {
            if (k == null || v == null || v.isBlank() || clean.size() >= MAX_FIXED_INPUTS) return;
            PromptVariable def = defined.get(k.trim());
            if (def == null) return;
            String val = v.trim();
            if ("select".equalsIgnoreCase(def.getType()) && def.getOptions() != null && !def.getOptions().isEmpty()
                    && !def.getOptions().contains(val)) {
                return;
            }
            clean.put(def.getKey(), val);
        });
        return clean.isEmpty() ? null : writeJson(clean);
    }

    private static String trimToNull(String text, int maxLen) {
        if (text == null || text.isBlank()) return null;
        String t = text.trim();
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static String generateCode() {
        byte[] bytes = new byte[12];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String generateBridgeSecret() {
        byte[] bytes = new byte[18];
        RANDOM.nextBytes(bytes);
        return "chsec_" + HexFormat.of().formatHex(bytes);
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
