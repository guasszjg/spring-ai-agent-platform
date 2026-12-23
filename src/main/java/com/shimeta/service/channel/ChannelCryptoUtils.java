package com.shimeta.service.channel;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 第三方发布渠道协议加解密与验签工具（纯 JDK 实现，无额外三方 SDK 依赖）：
 * 1. 飞书事件回调 AES-256-CBC 解密（SHA-256(encryptKey)）
 * 2. 钉钉机器人 HMAC-SHA256 验签
 * 3. 企业微信 / 微信公众号标准 WXBizMsgCrypt（SHA1 验签 + AES-256-CBC PKCS#7 加解密）
 * 4. 防 XXE 安全 XML 解析与 CDATA 回复构造
 */
public final class ChannelCryptoUtils {

    private static final SecureRandom RANDOM = new SecureRandom();

    private ChannelCryptoUtils() {
    }

    /** 微信/企微标准 SHA1 字典序签名 */
    public static String sha1Signature(String... parts) {
        String[] clean = Arrays.stream(parts)
                .map(p -> p == null ? "" : p)
                .sorted()
                .toArray(String[]::new);
        String joined = String.join("", clean);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest(joined.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-1 计算失败", e);
        }
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /** 钉钉机器人回调验签：Base64(HmacSHA256(secret, timestamp + "\n" + secret)) */
    public static String computeDingTalkSign(String secret, String timestamp) {
        try {
            String stringToSign = timestamp + "\n" + secret;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] signData = mac.doFinal(stringToSign.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(signData);
        } catch (Exception e) {
            throw new IllegalStateException("钉钉签名计算失败", e);
        }
    }

    public static boolean verifyDingTalkSign(String secret, String timestamp, String sign, long nowMillis) {
        if (secret == null || secret.isBlank() || timestamp == null || timestamp.isBlank() || sign == null || sign.isBlank()) {
            return false;
        }
        try {
            long ts = Long.parseLong(timestamp.trim());
            if (Math.abs(nowMillis - ts) > 3600_000L) {
                return false;
            }
        } catch (NumberFormatException e) {
            return false;
        }
        String expected = computeDingTalkSign(secret, timestamp.trim());
        return constantTimeEquals(expected, sign.trim());
    }

    /** 飞书事件回调解密：key = SHA-256(encryptKey)，前 16 字节为 IV，其余为 AES-256-CBC/PKCS5Padding 密文 */
    public static String decryptFeishuEvent(String encryptKey, String cipherBase64) {
        if (encryptKey == null || encryptKey.isBlank()) {
            throw new IllegalArgumentException("未配置飞书 Encrypt Key");
        }
        try {
            byte[] keyBytes = MessageDigest.getInstance("SHA-256").digest(encryptKey.getBytes(StandardCharsets.UTF_8));
            byte[] raw = Base64.getDecoder().decode(cipherBase64.trim());
            if (raw.length <= 16) {
                throw new IllegalArgumentException("飞书密文长度异常");
            }
            byte[] iv = Arrays.copyOfRange(raw, 0, 16);
            byte[] encrypted = Arrays.copyOfRange(raw, 16, raw.length);
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new IvParameterSpec(iv));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("飞书事件解密失败，请检查 Encrypt Key 是否正确", e);
        }
    }

    /** 供单测与联调使用：按飞书规范加密明文 */
    public static String encryptFeishuEvent(String encryptKey, String plainText) {
        try {
            byte[] keyBytes = MessageDigest.getInstance("SHA-256").digest(encryptKey.getBytes(StandardCharsets.UTF_8));
            byte[] iv = new byte[16];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(keyBytes, "AES"), new IvParameterSpec(iv));
            byte[] encrypted = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            throw new IllegalStateException("飞书事件加密失败", e);
        }
    }

    /** 校验 43 位 EncodingAESKey 并解码为 32 字节 AES 密钥 */
    public static byte[] decodeWxAesKey(String encodingAesKey) {
        if (encodingAesKey == null || encodingAesKey.isBlank()) {
            throw new IllegalArgumentException("未配置 EncodingAESKey");
        }
        String trimmed = encodingAesKey.trim();
        String padded = trimmed.endsWith("=") ? trimmed : trimmed + "=";
        byte[] key;
        try {
            key = Base64.getDecoder().decode(padded);
        } catch (Exception e) {
            throw new IllegalArgumentException("EncodingAESKey 格式错误（应为 43 位字符）");
        }
        if (key.length != 32) {
            throw new IllegalArgumentException("EncodingAESKey 长度错误（解码后须为 32 字节）");
        }
        return key;
    }

    /** 企业微信 / 微信公众号 WXBizMsgCrypt AES-256-CBC 解密 */
    public static WxDecrypted decryptWeChatAes(String encodingAesKey, String cipherBase64, String expectedReceiveId) {
        byte[] aesKey = decodeWxAesKey(encodingAesKey);
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            SecretKeySpec keySpec = new SecretKeySpec(aesKey, "AES");
            IvParameterSpec iv = new IvParameterSpec(Arrays.copyOfRange(aesKey, 0, 16));
            cipher.init(Cipher.DECRYPT_MODE, keySpec, iv);
            byte[] encrypted = Base64.getDecoder().decode(cipherBase64.trim());
            byte[] padded = cipher.doFinal(encrypted);
            byte[] original = stripPkcs7Padding(padded);
            if (original.length < 20) {
                throw new IllegalArgumentException("解密后报文长度不足");
            }
            int msgLen = ByteBuffer.wrap(original, 16, 4).getInt();
            if (msgLen < 0 || 20 + msgLen > original.length) {
                throw new IllegalArgumentException("报文长度字段无效");
            }
            String content = new String(original, 20, msgLen, StandardCharsets.UTF_8);
            String receiveId = new String(original, 20 + msgLen, original.length - (20 + msgLen), StandardCharsets.UTF_8);
            if (expectedReceiveId != null && !expectedReceiveId.isBlank()
                    && !expectedReceiveId.trim().equals(receiveId)) {
                throw new IllegalArgumentException("receiveId 校验不匹配");
            }
            return new WxDecrypted(content, receiveId);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("微信/企微密文解密失败，请检查 AES Key 是否正确", e);
        }
    }

    /** 企业微信 / 微信公众号 WXBizMsgCrypt AES-256-CBC 加密 */
    public static String encryptWeChatAes(String encodingAesKey, String plainText, String receiveId) {
        byte[] aesKey = decodeWxAesKey(encodingAesKey);
        try {
            byte[] random16 = new byte[16];
            RANDOM.nextBytes(random16);
            byte[] msgBytes = plainText.getBytes(StandardCharsets.UTF_8);
            byte[] idBytes = (receiveId == null ? "" : receiveId).getBytes(StandardCharsets.UTF_8);
            ByteBuffer buf = ByteBuffer.allocate(16 + 4 + msgBytes.length + idBytes.length);
            buf.put(random16);
            buf.putInt(msgBytes.length);
            buf.put(msgBytes);
            buf.put(idBytes);
            byte[] padded = addPkcs7Padding(buf.array(), 32);
            Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
                    new IvParameterSpec(Arrays.copyOfRange(aesKey, 0, 16)));
            return Base64.getEncoder().encodeToString(cipher.doFinal(padded));
        } catch (Exception e) {
            throw new IllegalStateException("微信/企微回复加密失败", e);
        }
    }

    private static byte[] addPkcs7Padding(byte[] src, int blockSize) {
        int pad = blockSize - (src.length % blockSize);
        if (pad == 0) {
            pad = blockSize;
        }
        byte[] out = Arrays.copyOf(src, src.length + pad);
        Arrays.fill(out, src.length, out.length, (byte) pad);
        return out;
    }

    private static byte[] stripPkcs7Padding(byte[] padded) {
        if (padded.length == 0) {
            throw new IllegalArgumentException("空密文");
        }
        int pad = padded[padded.length - 1] & 0xFF;
        if (pad < 1 || pad > 32 || pad > padded.length) {
            throw new IllegalArgumentException("PKCS#7 填充字节无效");
        }
        return Arrays.copyOfRange(padded, 0, padded.length - pad);
    }

    /** 防 XXE 解析扁平 XML（微信公众号 / 企微回调报文） */
    public static Map<String, String> parseFlatXml(String xml) {
        Map<String, String> map = new LinkedHashMap<>();
        if (xml == null || xml.isBlank()) {
            return map;
        }
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setExpandEntityReferences(false);
            Document doc = dbf.newDocumentBuilder().parse(new InputSource(new StringReader(xml.trim())));
            Element root = doc.getDocumentElement();
            if (root == null) {
                return map;
            }
            NodeList children = root.getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                if (children.item(i) instanceof Element el) {
                    map.put(el.getTagName(), el.getTextContent());
                }
            }
            return map;
        } catch (Exception e) {
            throw new IllegalArgumentException("XML 报文解析失败: " + e.getMessage(), e);
        }
    }

    public static String escapeCdata(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("]]>", "]]]]><![CDATA[>");
    }

    public static String buildWeChatTextReplyXml(String toUser, String fromUser, long createTimeSec, String content) {
        return "<xml>"
                + "<ToUserName><![CDATA[" + escapeCdata(toUser) + "]]></ToUserName>"
                + "<FromUserName><![CDATA[" + escapeCdata(fromUser) + "]]></FromUserName>"
                + "<CreateTime>" + createTimeSec + "</CreateTime>"
                + "<MsgType><![CDATA[text]]></MsgType>"
                + "<Content><![CDATA[" + escapeCdata(content) + "]]></Content>"
                + "</xml>";
    }

    public static String buildWeChatEncryptedReplyXml(String encodingAesKey, String token, String receiveId,
                                                      String plainXml, String timestamp, String nonce) {
        String encrypted = encryptWeChatAes(encodingAesKey, plainXml, receiveId);
        String sig = sha1Signature(token, timestamp, nonce, encrypted);
        return "<xml>"
                + "<Encrypt><![CDATA[" + escapeCdata(encrypted) + "]]></Encrypt>"
                + "<MsgSignature><![CDATA[" + escapeCdata(sig) + "]]></MsgSignature>"
                + "<TimeStamp>" + timestamp + "</TimeStamp>"
                + "<Nonce><![CDATA[" + escapeCdata(nonce) + "]]></Nonce>"
                + "</xml>";
    }

    private static final byte[] ED25519_PKCS8_PREFIX = HexFormat.of().parseHex("302e020100300506032b657004220420");

    /** QQ 机器人官方 Webhook v2 Ed25519 签名：将 appSecret 重复填充至 32 字节作为 Ed25519 种子 */
    public static String signQqWebhook(String appSecret, String payload) {
        if (appSecret == null || appSecret.isBlank()) {
            throw new IllegalArgumentException("未配置 QQ 机器人 AppSecret");
        }
        try {
            byte[] seed = deriveQqEd25519Seed(appSecret.trim());
            byte[] pkcs8 = new byte[ED25519_PKCS8_PREFIX.length + 32];
            System.arraycopy(ED25519_PKCS8_PREFIX, 0, pkcs8, 0, ED25519_PKCS8_PREFIX.length);
            System.arraycopy(seed, 0, pkcs8, ED25519_PKCS8_PREFIX.length, 32);
            PrivateKey privateKey = KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
            Signature sig = Signature.getInstance("Ed25519");
            sig.initSign(privateKey);
            sig.update((payload == null ? "" : payload).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(sig.sign());
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("QQ Webhook Ed25519 签名失败", e);
        }
    }

    /** QQ 机器人回调验签（RFC 8032 Ed25519 为确定性签名，可直接恒定时间比对） */
    public static boolean verifyQqSignature(String appSecret, String timestamp, String rawBody, String signatureHex) {
        if (appSecret == null || appSecret.isBlank() || timestamp == null || timestamp.isBlank()
                || signatureHex == null || signatureHex.isBlank()) {
            return false;
        }
        String expected = signQqWebhook(appSecret, timestamp.trim() + (rawBody == null ? "" : rawBody));
        return constantTimeEquals(expected.toLowerCase(), signatureHex.trim().toLowerCase());
    }

    private static byte[] deriveQqEd25519Seed(String secret) {
        byte[] src = secret.getBytes(StandardCharsets.UTF_8);
        byte[] seed = new byte[32];
        for (int i = 0; i < 32; i++) {
            seed[i] = src[i % src.length];
        }
        return seed;
    }

    public record WxDecrypted(String content, String receiveId) {}
}
