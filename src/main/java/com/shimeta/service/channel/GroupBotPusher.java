package com.shimeta.service.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.PublicUrlResolver;
import com.shimeta.model.AgentPublishChannel;
import com.shimeta.repository.AgentPublishChannelRepository;
import com.shimeta.workflow.HandoffNotifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把工作流任务的结果（文字和图片）推到群机器人。
 * 企业微信直接传图片内容；钉钉只能引用公网图片地址；飞书要先用自建应用上传换 image_key，
 * 应用凭据取自本工作流发布渠道里的飞书应用。
 */
@Component
public class GroupBotPusher {

    private static final Logger log = LoggerFactory.getLogger(GroupBotPusher.class);
    private static final Pattern MARKDOWN_IMAGE = Pattern.compile("!\\[[^\\]]*]\\(\\s*([^)\\s]+)[^)]*\\)");
    static final int WECOM_MAX_BYTES = 2 * 1024 * 1024;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();
    private final ChannelMedia media;
    private final PublicUrlResolver urls;
    private final AgentPublishChannelRepository channels;
    private final PublishChannelService channelService;

    public GroupBotPusher(ChannelMedia media, PublicUrlResolver urls, AgentPublishChannelRepository channels,
                          PublishChannelService channelService) {
        this.media = media;
        this.urls = urls;
        this.channels = channels;
        this.channelService = channelService;
    }

    /**
     * 先发文字，再逐张发图（最多 3 张）。失败只记日志；图片发不出去时在群里说明原因。
     *
     * @param target 本工作流在发布渠道里的目标编号（wf:...）
     */
    public void push(String url, String target, String title, String body, List<String> images) {
        if (!HandoffNotifier.allowed(url)) {
            return;
        }
        URI hook = URI.create(url.strip());
        LinkedHashSet<String> all = new LinkedHashSet<>(images == null ? List.of() : images);
        Matcher m = MARKDOWN_IMAGE.matcher(body == null ? "" : body);
        while (m.find()) {
            all.add(m.group(1));
        }
        String text = MARKDOWN_IMAGE.matcher(body == null ? "" : body).replaceAll("").strip();
        trySend(hook, HandoffNotifier.payload(url, title + "\n" + text));

        List<String> picked = all.stream().filter(u -> u != null && !u.isBlank()).limit(ChannelMedia.MAX_IMAGES).toList();
        int failed = 0;
        String reason = null;
        for (String image : picked) {
            try {
                send(hook, imageMessage(hook, target, title, image));
            } catch (Exception e) {
                failed++;
                reason = e instanceof IllegalStateException ? e.getMessage() : "发送出错";
                log.warn("群机器人发图失败: {}", e.getMessage());
            }
        }
        if (failed > 0) {
            trySend(hook, HandoffNotifier.payload(url, title + "\n有 " + failed + " 张图没发出：" + reason));
        }
    }

    private Map<String, Object> imageMessage(URI hook, String target, String title, String image) throws Exception {
        String host = hook.getHost().toLowerCase();
        String base = urls.baseUrl(null);
        if (host.endsWith("dingtalk.com")) {
            String full = ChannelMedia.absolute(image, base);
            if (!full.startsWith("http://") && !full.startsWith("https://")) {
                throw new IllegalStateException("钉钉需要平台配置公网访问地址（app.public-base-url）");
            }
            return Map.of("msgtype", "markdown", "markdown",
                    Map.of("title", title, "text", title + "\n\n![图片](" + full + ")"));
        }
        ChannelMedia.Picture picture = media.load(image, base)
                .orElseThrow(() -> new IllegalStateException("图片读取失败"));
        if (host.equals("qyapi.weixin.qq.com")) {
            ChannelMedia.Picture small = shrink(picture, WECOM_MAX_BYTES);
            return Map.of("msgtype", "image", "image", Map.of("base64", small.base64(), "md5", small.md5()));
        }
        String key = feishuImageKey(host, target, picture);
        return Map.of("msg_type", "post", "content", Map.of("post", Map.of("zh_cn",
                Map.of("title", title, "content", List.of(List.of(Map.of("tag", "img", "image_key", key)))))));
    }

    private String feishuImageKey(String host, String target, ChannelMedia.Picture picture) throws Exception {
        AgentPublishChannel channel = channels
                .findByAgentIdAndChannelTypeOrderByCreatedAtDesc(target,
                        AgentPublishChannel.ChannelType.FEISHU.slug())
                .stream()
                .filter(c -> AgentPublishChannel.STATUS_ACTIVE.equals(c.getStatus()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("飞书发图需要在本工作流的发布渠道里配好飞书应用"));
        String appId = channelService.readConfig(channel).get("appId");
        String secret = channelService.readSecrets(channel).get("appSecret");
        if (appId == null || appId.isBlank() || secret == null || secret.isBlank()) {
            throw new IllegalStateException("飞书发布渠道没有填 App ID 和 App Secret");
        }
        String api = "https://" + (host.endsWith("larksuite.com") ? "open.larksuite.com" : "open.feishu.cn") + "/open-apis";
        String token = post(URI.create(api + "/auth/v3/tenant_access_token/internal"), "application/json; charset=utf-8",
                json.writeValueAsBytes(Map.of("app_id", appId, "app_secret", secret)), null)
                .path("tenant_access_token").asText("");
        if (token.isEmpty()) {
            throw new IllegalStateException("飞书应用凭据无效");
        }
        ChannelMedia.Multipart multipart = ChannelMedia.multipart(Map.of("image_type", "message"), "image", picture);
        String key = post(URI.create(api + "/im/v1/images"), multipart.contentType(), multipart.body(), token)
                .path("data").path("image_key").asText("");
        if (key.isEmpty()) {
            throw new IllegalStateException("飞书图片上传失败，检查应用是否开通图片上传权限");
        }
        return key;
    }

    private void trySend(URI hook, Map<String, Object> message) {
        try {
            send(hook, message);
        } catch (Exception e) {
            log.warn("群机器人通知发送失败: {}", e.getMessage());
        }
    }

    private void send(URI hook, Map<String, Object> message) throws Exception {
        JsonNode reply = post(hook, "application/json; charset=utf-8",
                json.writeValueAsString(message).getBytes(StandardCharsets.UTF_8), null);
        int code = reply.path("errcode").asInt(reply.path("code").asInt(0));
        if (code != 0) {
            throw new IllegalStateException("群机器人拒收：" + reply.path("errmsg").asText(reply.path("msg").asText("")));
        }
    }

    /** 只会访问三家官方地址；测试里替换 */
    JsonNode post(URI uri, String contentType, byte[] body, String bearer) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        HttpResponse<String> response = http.send(request.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return json.readTree(response.body());
    }

    /** 超过上限的图缩小并转成 JPG */
    static ChannelMedia.Picture shrink(ChannelMedia.Picture picture, int maxBytes) throws Exception {
        if (picture.bytes().length <= maxBytes) {
            return picture;
        }
        BufferedImage source = ImageIO.read(new ByteArrayInputStream(picture.bytes()));
        if (source == null) {
            throw new IllegalStateException("图片太大");
        }
        List<Double> scales = new ArrayList<>(List.of(1.0, 0.75, 0.5, 0.35, 0.25, 0.15));
        for (double scale : scales) {
            int width = Math.max(1, (int) (source.getWidth() * scale));
            int height = Math.max(1, (int) (source.getHeight() * scale));
            BufferedImage target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = target.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(source, 0, 0, width, height, Color.WHITE, null);
            g.dispose();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(target, "jpg", out);
            if (out.size() <= maxBytes) {
                return new ChannelMedia.Picture(out.toByteArray(), "image/jpeg");
            }
        }
        throw new IllegalStateException("图片太大");
    }
}
