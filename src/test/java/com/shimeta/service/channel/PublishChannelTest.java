package com.shimeta.service.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.PublicUrlResolver;
import com.shimeta.config.SecretCrypto;
import com.shimeta.model.Agent;
import com.shimeta.model.AgentPublishChannel;
import com.shimeta.model.AgentStatus;
import com.shimeta.model.ApiResponse;
import com.shimeta.model.AppUser;
import com.shimeta.model.OpenApiKey;
import com.shimeta.model.UserRole;
import com.shimeta.repository.AgentConversationRepository;
import com.shimeta.repository.AgentPublishChannelRepository;
import com.shimeta.repository.AgentRepository;
import com.shimeta.repository.UserRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.security.ratelimit.RateLimiter;
import com.shimeta.service.AuditRecorder;
import com.shimeta.service.OpenApiKeyService;
import com.shimeta.service.OpenChatService;
import com.shimeta.service.ResourceAuthorizationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PublishChannelTest {

    private static final String TEST_WX_AES_KEY = Base64.getEncoder().encodeToString(new byte[]{
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16,
            17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32
    }).replace("=", "");

    @Mock
    private AgentPublishChannelRepository channelRepository;
    @Mock
    private AgentRepository agentRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private ResourceAuthorizationService authorizationService;
    @Mock
    private OpenApiKeyService keyService;
    @Mock
    private AuditRecorder auditRecorder;
    @Mock
    private AgentConversationRepository conversationRepository;
    @Mock
    private OpenChatService openChatService;
    @Mock
    private RateLimiter rateLimiter;

    private ObjectMapper objectMapper;
    private SecretCrypto secretCrypto;
    private PublishChannelService channelService;
    private PublishChannelDispatchService dispatchService;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper();
        secretCrypto = new SecretCrypto("unit-test-channel-secret");
        PublicUrlResolver urlResolver = new PublicUrlResolver("https://agent.example.com");
        channelService = new PublishChannelService(
                channelRepository, agentRepository, userRepository, authorizationService,
                keyService, auditRecorder, secretCrypto, urlResolver, objectMapper
        );
        dispatchService = new PublishChannelDispatchService(
                channelRepository, channelService, keyService, userRepository,
                conversationRepository, openChatService, rateLimiter, objectMapper
        );
    }

    @Test
    void crypto_feishuEncryptDecryptRoundTrip() {
        String plain = "{\"type\":\"url_verification\",\"challenge\":\"ch-123456\"}";
        String enc = ChannelCryptoUtils.encryptFeishuEvent("my-encrypt-key", plain);
        assertEquals(plain, ChannelCryptoUtils.decryptFeishuEvent("my-encrypt-key", enc));
        assertThrows(IllegalArgumentException.class,
                () -> ChannelCryptoUtils.decryptFeishuEvent("wrong-key", enc));
    }

    @Test
    void crypto_dingTalkSignatureVerification() {
        long now = 1_700_000_000_000L;
        String ts = String.valueOf(now);
        String sign = ChannelCryptoUtils.computeDingTalkSign("dt-secret-xyz", ts);
        assertTrue(ChannelCryptoUtils.verifyDingTalkSign("dt-secret-xyz", ts, sign, now + 5000));
        assertFalse(ChannelCryptoUtils.verifyDingTalkSign("dt-secret-xyz", ts, "bad-sign", now));
        assertFalse(ChannelCryptoUtils.verifyDingTalkSign("dt-secret-xyz", String.valueOf(now - 7_200_000L), sign, now));
    }

    @Test
    void crypto_weChatAesEncryptDecryptAndXmlSafety() {
        String xml = "<xml><ToUserName><![CDATA[bot]]></ToUserName><Content><![CDATA[你好]]></Content></xml>";
        String enc = ChannelCryptoUtils.encryptWeChatAes(TEST_WX_AES_KEY, xml, "ww123456");
        ChannelCryptoUtils.WxDecrypted dec = ChannelCryptoUtils.decryptWeChatAes(TEST_WX_AES_KEY, enc, "ww123456");
        assertEquals(xml, dec.content());
        assertEquals("ww123456", dec.receiveId());
        assertThrows(IllegalArgumentException.class,
                () -> ChannelCryptoUtils.decryptWeChatAes(TEST_WX_AES_KEY, enc, "wrong-corp"));

        Map<String, String> parsed = ChannelCryptoUtils.parseFlatXml(xml);
        assertEquals("bot", parsed.get("ToUserName"));
        assertEquals("你好", parsed.get("Content"));

        String xxe = "<!DOCTYPE foo [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><xml><Content>&xxe;</Content></xml>";
        assertThrows(IllegalArgumentException.class, () -> ChannelCryptoUtils.parseFlatXml(xxe));
    }

    @Test
    void service_createWeChatPersonalShouldGenerateBridgeSecretAndBindManagedKey() {
        CurrentActor actor = new CurrentActor("u1", "admin", UserRole.SUPER_ADMIN);
        Agent agent = new Agent();
        agent.setId("agent-1");
        agent.setOwnerId("u1");
        agent.setStatus(AgentStatus.RUNNING);

        AppUser user = new AppUser();
        user.setId("u1");
        OpenApiKey managedKey = new OpenApiKey();
        managedKey.setId("key-managed-1");

        when(agentRepository.findById("agent-1")).thenReturn(Optional.of(agent));
        when(authorizationService.canManageAgent(actor, agent)).thenReturn(true);
        when(channelRepository.countByAgentId("agent-1")).thenReturn(0L);
        when(userRepository.findById("u1")).thenReturn(Optional.of(user));
        when(keyService.createManagedChatKey(eq("u1"), eq("u1"), any(), eq("agent-1"), anyString(),
                eq(OpenApiKeyService.MANAGED_BY_PUBLISH_CHANNEL))).thenReturn(managedKey);
        when(channelRepository.save(any(AgentPublishChannel.class))).thenAnswer(inv -> inv.getArgument(0));

        PublishChannelService.ChannelRequest req = new PublishChannelService.ChannelRequest(
                "WECHAT_PERSONAL", "华南微信客服", 60, 100000L, 10000L,
                null, false, "AT_ONLY", List.of(), "你好", null, null, Map.of(), Map.of());

        Map<String, Object> view = channelService.create("agent-1", req, actor, null);

        assertEquals("WECHAT_PERSONAL", view.get("channelType"));
        assertEquals("ACTIVE", view.get("state"));
        assertTrue(String.valueOf(view.get("callbackUrl")).startsWith("https://agent.example.com/webhooks/channels/wechat-personal/"));
        assertNotNull(view.get("bridgeSecret"));
        assertTrue(String.valueOf(view.get("bridgeSecret")).startsWith("chsec_"));
    }

    @Test
    void dispatch_feishuEncryptedUrlVerificationShouldReturnChallenge() throws Exception {
        AgentPublishChannel ch = new AgentPublishChannel();
        ch.setId("ch-fs1");
        ch.setAgentId("agent-1");
        ch.setChannelType("FEISHU");
        ch.setCode("fs-code");
        ch.setSecretsCipher(secretCrypto.encrypt(objectMapper.writeValueAsString(
                Map.of("appSecret", "sec", "encryptKey", "enc-key-99", "verificationToken", "vtok-1"))));

        when(channelRepository.findByCode("fs-code")).thenReturn(Optional.of(ch));

        String inner = "{\"type\":\"url_verification\",\"token\":\"vtok-1\",\"challenge\":\"ok-challenge-88\"}";
        String body = objectMapper.writeValueAsString(Map.of("encrypt", ChannelCryptoUtils.encryptFeishuEvent("enc-key-99", inner)));

        ResponseEntity<Map<String, Object>> resp = dispatchService.handleFeishu("fs-code", body, null);
        assertEquals(200, resp.getStatusCode().value());
        assertEquals("ok-challenge-88", resp.getBody().get("challenge"));
    }

    @Test
    void dispatch_wecomVerifyShouldDecryptEchostr() throws Exception {
        AgentPublishChannel ch = new AgentPublishChannel();
        ch.setId("ch-wc1");
        ch.setAgentId("agent-1");
        ch.setChannelType("WECOM");
        ch.setCode("wc-code");
        ch.setConfigJson(objectMapper.writeValueAsString(Map.of("corpId", "ww999")));
        ch.setSecretsCipher(secretCrypto.encrypt(objectMapper.writeValueAsString(
                Map.of("token", "wc-token", "aesKey", TEST_WX_AES_KEY))));

        when(channelRepository.findByCode("wc-code")).thenReturn(Optional.of(ch));

        String echostr = ChannelCryptoUtils.encryptWeChatAes(TEST_WX_AES_KEY, "echo-hello-2026", "ww999");
        String ts = "1700000100";
        String nonce = "nonce123";
        String sig = ChannelCryptoUtils.sha1Signature("wc-token", ts, nonce, echostr);

        ResponseEntity<String> resp = dispatchService.handleWeComVerify("wc-code", sig, ts, nonce, echostr);
        assertEquals(200, resp.getStatusCode().value());
        assertEquals("echo-hello-2026", resp.getBody());
    }

    @Test
    void dispatch_wechatPersonalShouldVerifySecretEnforceGroupTriggerAndInvokeOpenChat() throws Exception {
        AgentPublishChannel ch = new AgentPublishChannel();
        ch.setId("ch-wxp1");
        ch.setAgentId("agent-1");
        ch.setChannelType("WECHAT_PERSONAL");
        ch.setCode("wxp-code");
        ch.setName("微信桥接");
        ch.setStatus("ACTIVE");
        ch.setTriggerMode("AT_ONLY");
        ch.setRpmLimit(60);
        ch.setApiKeyId("key-1");
        ch.setSecretsCipher(secretCrypto.encrypt(objectMapper.writeValueAsString(Map.of("bridgeSecret", "chsec_test_123"))));

        OpenApiKey key = new OpenApiKey();
        key.setId("key-1");
        key.setOwnerId("u1");
        AppUser owner = new AppUser();
        owner.setId("u1");
        owner.setUsername("admin");
        owner.setRole("SUPER_ADMIN");

        when(channelRepository.findByCode("wxp-code")).thenReturn(Optional.of(ch));
        when(rateLimiter.tryConsume(anyString(), eq(1), eq(60))).thenReturn(new RateLimiter.Result(true, 60L, 59L, 60L));
        when(keyService.findUsableManaged("key-1")).thenReturn(Optional.of(key));
        when(userRepository.findById("u1")).thenReturn(Optional.of(owner));
        when(conversationRepository.findTop50ByAgentIdAndAccountOrderByUpdatedAtDesc(eq("agent-1"), anyString()))
                .thenReturn(List.of());
        when(openChatService.chat(any(), any(), any())).thenReturn(ResponseEntity.ok(ApiResponse.ok(Map.of(
                "reply", "您好，营业时间为 10:00-22:00",
                "conversation_id", "conv-99",
                "tokens_used", 128
        ))));

        // 1) 错误密钥返回 401
        ResponseEntity<Map<String, Object>> bad = dispatchService.handleWeChatPersonal(
                "wxp-code", "wrong-secret", null, Map.of("content", "hi"), null);
        assertEquals(401, bad.getStatusCode().value());

        // 2) 群聊未 @机器人 -> 忽略
        ResponseEntity<Map<String, Object>> ignored = dispatchService.handleWeChatPersonal(
                "wxp-code", "chsec_test_123", null,
                Map.of("senderId", "u1", "roomId", "room1", "isGroup", true, "isAtBot", false, "content", "大家中午吃啥"), null);
        assertEquals(200, ignored.getStatusCode().value());
        assertEquals(true, ignored.getBody().get("ignored"));

        // 3) 群聊 @机器人 -> 正常回复并记录用量
        ResponseEntity<Map<String, Object>> ok = dispatchService.handleWeChatPersonal(
                "wxp-code", "chsec_test_123", null,
                Map.of("senderId", "u1", "roomId", "room1", "isGroup", true, "isAtBot", true, "content", "@小助手 营业时间几点？"), null);
        assertEquals(200, ok.getStatusCode().value());
        assertEquals(true, ok.getBody().get("success"));
        assertEquals(false, ok.getBody().get("ignored"));
        assertEquals("您好，营业时间为 10:00-22:00", ok.getBody().get("reply"));
        assertEquals(128L, ok.getBody().get("tokens"));
        verify(channelRepository).recordSuccessUsage(eq("ch-wxp1"), eq(128L), any(), any());
    }

    @Test
    void dispatch_qqWebhookShouldSignOp13ChallengeAndVerifyEd25519Header() throws Exception {
        String secret = "qq-bot-secret-2026";
        AgentPublishChannel ch = new AgentPublishChannel();
        ch.setId("ch-qq1");
        ch.setAgentId("agent-1");
        ch.setChannelType("QQ");
        ch.setCode("qq-code");
        ch.setConfigJson(objectMapper.writeValueAsString(Map.of("appId", "102099999")));
        ch.setSecretsCipher(secretCrypto.encrypt(objectMapper.writeValueAsString(Map.of("appSecret", secret))));

        when(channelRepository.findByCode("qq-code")).thenReturn(Optional.of(ch));

        String rawBody = "{\"op\":13,\"d\":{\"plain_token\":\"pt-hello-888\",\"event_ts\":\"1734940000\"}}";
        String ts = "1734940000";
        String validHeaderSig = ChannelCryptoUtils.signQqWebhook(secret, ts + rawBody);

        // 1) 错误签名拒绝 401
        ResponseEntity<Map<String, Object>> bad = dispatchService.handleQq("qq-code", ts, "00deadbeef", rawBody, null);
        assertEquals(401, bad.getStatusCode().value());

        // 2) 正确签名通过并返回 Ed25519 挑战签名
        ResponseEntity<Map<String, Object>> ok = dispatchService.handleQq("qq-code", ts, validHeaderSig, rawBody, null);
        assertEquals(200, ok.getStatusCode().value());
        assertEquals("pt-hello-888", ok.getBody().get("plain_token"));
        assertEquals(ChannelCryptoUtils.signQqWebhook(secret, "1734940000pt-hello-888"), ok.getBody().get("signature"));
    }
}
