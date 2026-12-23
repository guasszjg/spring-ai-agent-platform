package com.shimeta.controller;

import com.shimeta.service.channel.PublishChannelDispatchService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 第三方发布渠道公开回调入口（免登录，由各平台独立验签/密钥鉴权）：
 * - POST /webhooks/channels/feishu/{code}
 * - POST /webhooks/channels/dingtalk/{code}
 * - GET/POST /webhooks/channels/wecom/{code}
 * - GET/POST /webhooks/channels/wechat-mp/{code}
 * - POST /webhooks/channels/wechat-personal/{code}
 */
@RestController
@RequestMapping("/webhooks/channels")
public class PublishChannelWebhookController {

    private final PublishChannelDispatchService dispatchService;

    public PublishChannelWebhookController(PublishChannelDispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @PostMapping("/feishu/{code}")
    public ResponseEntity<Map<String, Object>> feishu(@PathVariable String code,
                                                      @RequestBody String rawBody,
                                                      HttpServletRequest request) {
        return dispatchService.handleFeishu(code, rawBody, request);
    }

    @PostMapping("/dingtalk/{code}")
    public ResponseEntity<Map<String, Object>> dingtalk(@PathVariable String code,
                                                        @RequestHeader(value = "timestamp", required = false) String timestamp,
                                                        @RequestHeader(value = "sign", required = false) String sign,
                                                        @RequestBody String rawBody,
                                                        HttpServletRequest request) {
        return dispatchService.handleDingTalk(code, timestamp, sign, rawBody, request);
    }

    @GetMapping("/wecom/{code}")
    public ResponseEntity<String> wecomVerify(@PathVariable String code,
                                              @RequestParam(value = "msg_signature", required = false) String msgSignature,
                                              @RequestParam(value = "timestamp", required = false) String timestamp,
                                              @RequestParam(value = "nonce", required = false) String nonce,
                                              @RequestParam(value = "echostr", required = false) String echostr) {
        return dispatchService.handleWeComVerify(code, msgSignature, timestamp, nonce, echostr);
    }

    @PostMapping("/wecom/{code}")
    public ResponseEntity<String> wecomCallback(@PathVariable String code,
                                                @RequestParam(value = "msg_signature", required = false) String msgSignature,
                                                @RequestParam(value = "timestamp", required = false) String timestamp,
                                                @RequestParam(value = "nonce", required = false) String nonce,
                                                @RequestBody String rawBody,
                                                HttpServletRequest request) {
        return dispatchService.handleWeComCallback(code, msgSignature, timestamp, nonce, rawBody, request);
    }

    @GetMapping("/wechat-mp/{code}")
    public ResponseEntity<String> wechatMpVerify(@PathVariable String code,
                                                 @RequestParam(value = "signature", required = false) String signature,
                                                 @RequestParam(value = "timestamp", required = false) String timestamp,
                                                 @RequestParam(value = "nonce", required = false) String nonce,
                                                 @RequestParam(value = "echostr", required = false) String echostr) {
        return dispatchService.handleWeChatMpVerify(code, signature, timestamp, nonce, echostr);
    }

    @PostMapping("/wechat-mp/{code}")
    public ResponseEntity<String> wechatMpCallback(@PathVariable String code,
                                                   @RequestParam(value = "signature", required = false) String signature,
                                                   @RequestParam(value = "msg_signature", required = false) String msgSignature,
                                                   @RequestParam(value = "timestamp", required = false) String timestamp,
                                                   @RequestParam(value = "nonce", required = false) String nonce,
                                                   @RequestParam(value = "encrypt_type", required = false) String encryptType,
                                                   @RequestBody String rawBody,
                                                   HttpServletRequest request) {
        return dispatchService.handleWeChatMpCallback(code, signature, msgSignature, timestamp, nonce, encryptType, rawBody, request);
    }

    @PostMapping("/wechat-personal/{code}")
    public ResponseEntity<Map<String, Object>> wechatPersonal(
            @PathVariable String code,
            @RequestHeader(value = "X-Channel-Secret", required = false) String secretHeader,
            @RequestHeader(value = "Authorization", required = false) String authHeader,
            @RequestBody Map<String, Object> body,
            HttpServletRequest request) {
        return dispatchService.handleWeChatPersonal(code, secretHeader, authHeader, body, request);
    }

    @PostMapping("/qq/{code}")
    public ResponseEntity<Map<String, Object>> qq(
            @PathVariable String code,
            @RequestHeader(value = "X-Signature-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Signature-Ed25519", required = false) String signature,
            @RequestBody String rawBody,
            HttpServletRequest request) {
        return dispatchService.handleQq(code, timestamp, signature, rawBody, request);
    }
}
