package com.shimeta.service.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.PublicUrlResolver;
import com.shimeta.model.AgentPublishChannel;
import com.shimeta.repository.AgentPublishChannelRepository;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GroupBotPusherTest {

    private static final String WECOM = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=k";
    private static final String DING = "https://oapi.dingtalk.com/robot/send?access_token=t";
    private static final String FEISHU = "https://open.feishu.cn/open-apis/bot/v2/hook/h";

    private final ObjectMapper json = new ObjectMapper();
    private final List<String> sent = new ArrayList<>();
    private final ChannelMedia media = mock(ChannelMedia.class);
    private final AgentPublishChannelRepository channels = mock(AgentPublishChannelRepository.class);
    private final PublishChannelService channelService = mock(PublishChannelService.class);

    private GroupBotPusher pusher(String base) {
        when(media.load(any(), any())).thenReturn(Optional.of(new ChannelMedia.Picture(new byte[]{1, 2, 3}, "image/png")));
        return new GroupBotPusher(media, new PublicUrlResolver(base), channels, channelService) {
            @Override
            JsonNode post(URI uri, String contentType, byte[] body, String bearer) throws Exception {
                sent.add(uri.getPath() + " " + new String(body, StandardCharsets.UTF_8));
                if (uri.getPath().endsWith("/internal")) {
                    return json.readTree("{\"tenant_access_token\":\"tk\"}");
                }
                if (uri.getPath().endsWith("/images")) {
                    return json.readTree("{\"data\":{\"image_key\":\"img_1\"}}");
                }
                return json.readTree("{\"code\":0,\"errcode\":0}");
            }
        };
    }

    @Test
    void wecomSendsTextThenImageAndStripsMarkdown() {
        pusher("").push(WECOM, "wf:1", "【工作流】播报", "今天 ![图](/uploads/a.png) 有活动", List.of());
        assertEquals(2, sent.size());
        assertTrue(sent.get(0).contains("今天  有活动"));
        assertTrue(sent.get(1).contains("\"msgtype\":\"image\""));
    }

    @Test
    void dingTalkNeedsPublicAddress() {
        pusher("").push(DING, "wf:1", "【工作流】播报", "好", List.of("/uploads/a.png"));
        assertTrue(sent.get(1).contains("app.public-base-url"));

        sent.clear();
        pusher("https://a.example.com").push(DING, "wf:1", "【工作流】播报", "好", List.of("/uploads/a.png"));
        assertTrue(sent.get(1).contains("![图片](https://a.example.com/uploads/a.png)"));
    }

    @Test
    void feishuUsesTheWorkflowApp() {
        pusher("").push(FEISHU, "wf:1", "【工作流】播报", "好", List.of("/uploads/a.png"));
        assertTrue(sent.get(1).contains("飞书发图需要"));

        sent.clear();
        AgentPublishChannel channel = mock(AgentPublishChannel.class);
        when(channel.getStatus()).thenReturn(AgentPublishChannel.STATUS_ACTIVE);
        when(channels.findByAgentIdAndChannelTypeOrderByCreatedAtDesc("wf:1", "feishu")).thenReturn(List.of(channel));
        when(channelService.readConfig(channel)).thenReturn(Map.of("appId", "a"));
        when(channelService.readSecrets(channel)).thenReturn(Map.of("appSecret", "s"));
        pusher("").push(FEISHU, "wf:1", "【工作流】播报", "好", List.of("/uploads/a.png"));
        assertEquals(4, sent.size());
        assertTrue(sent.get(3).contains("\"image_key\":\"img_1\""));
    }

    @Test
    void unknownHostSendsNothing() {
        pusher("").push("https://evil.example.com/hook", "wf:1", "t", "b", List.of("/uploads/a.png"));
        assertTrue(sent.isEmpty());
    }
}
