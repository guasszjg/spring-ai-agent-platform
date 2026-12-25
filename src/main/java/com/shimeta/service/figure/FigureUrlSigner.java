package com.shimeta.service.figure;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 知识库图片的访问地址带签名和有效期：浏览器的 &lt;img&gt; 带不上登录态和分享凭证，所以每张图单独签名。
 * 签名只对一张图有效，过期失效；不提供永久公开地址。没有配置密钥时每次启动随机生成（重启后旧地址失效，
 * 历史会话重新打开时会重新签名）。
 */
@Component
public class FigureUrlSigner {

    private final byte[] secret;
    private final long ttlSeconds;

    public FigureUrlSigner(@Value("${app.figures.sign-secret:}") String configured,
                           @Value("${app.figures.url-ttl-hours:12}") long ttlHours) {
        if (configured != null && !configured.isBlank()) {
            this.secret = configured.getBytes(StandardCharsets.UTF_8);
        } else {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            this.secret = random;
        }
        this.ttlSeconds = Math.max(60, ttlHours * 3600);
    }

    public String contentUrl(String figureId) {
        return url(figureId, false, null);
    }

    public String thumbnailUrl(String figureId) {
        return url(figureId, true, null);
    }

    /**
     * @param keyId 开放接口 / 分享链接 / IM 机器人的凭证 ID：地址绑定这个凭证，凭证吊销、分享链接停用或重置后
     *              图片立即打不开；为空时只看有效期（管理端）
     */
    public String contentUrl(String figureId, String keyId) {
        return url(figureId, false, keyId);
    }

    public String thumbnailUrl(String figureId, String keyId) {
        return url(figureId, true, keyId);
    }

    private String url(String figureId, boolean thumb, String keyId) {
        long exp = System.currentTimeMillis() / 1000 + ttlSeconds;
        String k = keyId == null || keyId.isBlank() ? null : keyId;
        return "/figures/" + figureId + (thumb ? "/thumb" : "") + "?exp=" + exp
                + (k == null ? "" : "&k=" + java.net.URLEncoder.encode(k, StandardCharsets.UTF_8))
                + "&sig=" + sign(figureId, exp, k);
    }

    public boolean verify(String figureId, Long exp, String sig) {
        return verify(figureId, exp, null, sig);
    }

    public boolean verify(String figureId, Long exp, String keyId, String sig) {
        if (figureId == null || exp == null || sig == null || exp < System.currentTimeMillis() / 1000) {
            return false;
        }
        String k = keyId == null || keyId.isBlank() ? null : keyId;
        return MessageDigest.isEqual(sign(figureId, exp, k).getBytes(StandardCharsets.UTF_8), sig.getBytes(StandardCharsets.UTF_8));
    }

    String sign(String figureId, long exp) {
        return sign(figureId, exp, null);
    }

    String sign(String figureId, long exp, String keyId) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            String payload = figureId + "|" + exp + (keyId == null ? "" : "|" + keyId);
            byte[] h = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(h).substring(0, 32);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
