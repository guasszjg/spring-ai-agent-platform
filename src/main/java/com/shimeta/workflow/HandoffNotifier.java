package com.shimeta.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

/** 转人工时往值班群机器人发一条消息。只允许三家官方机器人地址，避免被用来访问内网。 */
@Component
public class HandoffNotifier {

    private static final Logger log = LoggerFactory.getLogger(HandoffNotifier.class);
    private static final Set<String> HOSTS = Set.of("open.feishu.cn", "open.larksuite.com", "oapi.dingtalk.com",
            "qyapi.weixin.qq.com");

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();

    public static boolean allowed(String url) {
        try {
            URI uri = URI.create(url.strip());
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && HOSTS.contains(uri.getHost().toLowerCase()) && uri.getUserInfo() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static Map<String, Object> payload(String url, String text) {
        String host = URI.create(url.strip()).getHost().toLowerCase();
        return host.endsWith("feishu.cn") || host.endsWith("larksuite.com")
                ? Map.of("msg_type", "text", "content", Map.of("text", text))
                : Map.of("msgtype", "text", "text", Map.of("content", text));
    }

    /** 异步发送，发不出去只记日志，不影响回答用户 */
    public void send(String url, String workflowName, String channel, String account, String question) {
        if (!allowed(url)) {
            return;
        }
        String who = account == null ? "" : account.length() > 24 ? account.substring(0, 24) + "…" : account;
        sendText(url, "【转人工】" + workflowName + "\n来源：" + channel + " " + who + "\n问题："
                + WorkflowRunService.summary(question));
    }

    /** 往群机器人发一段文字，异步，失败只记日志 */
    public void sendText(String url, String text) {
        if (!allowed(url)) {
            return;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url.strip()))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(payload(url, text)),
                            StandardCharsets.UTF_8))
                    .build();
            http.sendAsync(request, HttpResponse.BodyHandlers.discarding()).exceptionally(e -> {
                log.warn("群机器人通知发送失败: {}", e.getMessage());
                return null;
            });
        } catch (Exception e) {
            log.warn("群机器人通知发送失败: {}", e.getMessage());
        }
    }
}
