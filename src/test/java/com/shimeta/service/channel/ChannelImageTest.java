package com.shimeta.service.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.model.AgentPublishChannel;
import com.shimeta.service.channel.PublishChannelDispatchService.DispatchResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ChannelImageTest {

    private static final String BASE = "https://agent.example.com";

    @TempDir
    Path dir;

    private final List<String> urls = new ArrayList<>();
    private final List<String> bodies = new ArrayList<>();
    private PublishChannelDispatchService dispatch;
    private ChannelMedia media;
    private AgentPublishChannel ch;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        Path uploads = Files.createDirectories(dir.resolve("uploads/knowledge"));
        Files.write(uploads.resolve("a.png"), image("png"));
        media = new ChannelMedia();
        media.setUploadRoot(dir.resolve("uploads"));

        HttpClient http = mock(HttpClient.class);
        when(http.send(any(), any())).thenAnswer(inv -> {
            HttpRequest request = inv.getArgument(0);
            urls.add(request.uri().toString());
            bodies.add(read(request));
            HttpResponse<String> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(200);
            when(response.body()).thenReturn("{\"tenant_access_token\":\"t\",\"access_token\":\"t\",\"media_id\":\"m1\","
                    + "\"file_info\":\"f1\",\"data\":{\"image_key\":\"k1\"}}");
            return response;
        });

        dispatch = new PublishChannelDispatchService(null, null, null, null, null, null, null, new ObjectMapper());
        dispatch.setMedia(media, null);
        dispatch.setHttpClient(http);
        ch = new AgentPublishChannel();
        ch.setId("ch-1");
        ch.setName("客服");
    }

    @Test
    void picksFaqImagesThenFiguresAtMostThree() {
        Map<String, Object> data = Map.of(
                "images", List.of("/uploads/a.png", "/uploads/b.png"),
                "attachments", List.of(Map.of("url", "/figures/f1?sig=x"), Map.of("url", "/figures/f2?sig=x")));
        assertEquals(List.of("/uploads/a.png", "/uploads/b.png", "/figures/f1?sig=x"), ChannelMedia.imagesOf(data));
    }

    @Test
    void loadsLocalUploadButNotOutsideOfIt() throws Exception {
        Files.write(dir.resolve("secret.png"), image("png"));
        assertTrue(media.load(BASE + "/uploads/knowledge/a.png", BASE).isPresent());
        assertTrue(media.load("/uploads/knowledge/../../secret.png", BASE).isEmpty());
        assertTrue(media.load("http://127.0.0.1/a.png", BASE).isEmpty(), "不能读内网地址");
    }

    @Test
    void convertsGifToPngAndRejectsUnknownData() throws Exception {
        assertEquals("image/png", ChannelMedia.normalize(image("gif")).orElseThrow().mime());
        assertTrue(ChannelMedia.normalize("not an image".getBytes(StandardCharsets.UTF_8)).isEmpty());
    }

    @Test
    void feishuUploadsThenRepliesImageAfterText() {
        ReflectionTestUtils.invokeMethod(dispatch, "deliverFeishu", ch, Map.of("appId", "a"), Map.of("appSecret", "s"),
                "om_1", result("/uploads/knowledge/a.png"), BASE);
        List<String> paths = urls.stream().map(u -> u.substring(u.indexOf("/open-apis/") + 11)).toList();
        assertEquals(List.of("auth/v3/tenant_access_token/internal", "im/v1/messages/om_1/reply", "im/v1/images",
                "im/v1/messages/om_1/reply"), paths);
        assertTrue(bodies.get(3).contains("\"msg_type\":\"image\"") && bodies.get(3).contains("k1"));
    }

    @Test
    void qqGroupUploadsFileAndUsesNextSequence() {
        ReflectionTestUtils.invokeMethod(dispatch, "deliverQqV2", ch, Map.of("appId", "a"), Map.of("appSecret", "s"),
                "/v2/groups/g1", "msg1", result("/uploads/knowledge/a.png"), BASE);
        assertTrue(urls.get(2).endsWith("/v2/groups/g1/files"));
        assertTrue(bodies.get(2).contains("file_data"));
        assertTrue(bodies.get(3).contains("\"msg_type\":7") && bodies.get(3).contains("\"msg_seq\":2"));
    }

    @Test
    void wecomAndMpUploadMediaThenSendImage() {
        ReflectionTestUtils.invokeMethod(dispatch, "pushWeComImages", ch, Map.of("corpId", "c", "agentId", "1"),
                Map.of("corpSecret", "s"), "u1", List.of("/uploads/knowledge/a.png"), BASE);
        ReflectionTestUtils.invokeMethod(dispatch, "pushWeChatMpImages", ch, Map.of("appId", "a"),
                Map.of("appSecret", "s"), "o1", List.of("/uploads/knowledge/a.png"), BASE);
        assertTrue(urls.stream().anyMatch(u -> u.contains("qyapi.weixin.qq.com/cgi-bin/media/upload")));
        assertTrue(urls.stream().anyMatch(u -> u.contains("api.weixin.qq.com/cgi-bin/media/upload")));
        assertEquals(2, bodies.stream().filter(b -> b.contains("\"media_id\":\"m1\"")).count());
    }

    @Test
    void wecomBotPutsImageInStreamReply() {
        Map<String, Object> reply = ReflectionTestUtils.invokeMethod(dispatch, "weComBotReply",
                result("/uploads/knowledge/a.png"), BASE);
        assertEquals("stream", reply.get("msgtype"));
        Map<?, ?> stream = (Map<?, ?>) reply.get("stream");
        assertEquals(1, ((List<?>) stream.get("msg_item")).size());
        assertEquals(true, stream.get("finish"));
    }

    @Test
    void unreadableImageIsSentAsLink() {
        ReflectionTestUtils.invokeMethod(dispatch, "deliverFeishu", ch, Map.of("appId", "a"), Map.of("appSecret", "s"),
                "om_1", result("/uploads/knowledge/missing.png"), BASE);
        assertTrue(bodies.get(bodies.size() - 1).contains(BASE + "/uploads/knowledge/missing.png"));
    }

    private static DispatchResult result(String image) {
        return new DispatchResult(true, false, "你好", "c1", 1, 1, null, List.of(image), List.of());
    }

    private static byte[] image(String format) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB), format, out);
        return out.toByteArray();
    }

    private static String read(HttpRequest request) {
        if (request.bodyPublisher().isEmpty()) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        CompletableFuture<Void> done = new CompletableFuture<>();
        request.bodyPublisher().get().subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                out.writeBytes(bytes);
            }

            @Override
            public void onError(Throwable throwable) {
                done.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                done.complete(null);
            }
        });
        done.join();
        return out.toString(StandardCharsets.UTF_8);
    }
}
