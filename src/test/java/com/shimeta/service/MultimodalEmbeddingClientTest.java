package com.shimeta.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultimodalEmbeddingClientTest {

    private final MultimodalEmbeddingClient client = new MultimodalEmbeddingClient();

    private static MultimodalEmbeddingClient.Target target(String format) {
        return new MultimodalEmbeddingClient.Target("http://127.0.0.1:8002/v1", "", Map.of(), "vl-emb", format);
    }

    @Test
    void endpointPerFormat() {
        assertEquals("http://127.0.0.1:8002/v1/embeddings", MultimodalEmbeddingClient.endpoint("http://127.0.0.1:8002/v1", "VLLM_CHAT"));
        assertEquals(MultimodalEmbeddingClient.DASHSCOPE_DEFAULT, MultimodalEmbeddingClient.endpoint("", "DASHSCOPE_MM"));
        // 填的是兼容模式地址时，换成同一个主机上的多模态接口
        assertEquals("https://dashscope-intl.aliyuncs.com" + MultimodalEmbeddingClient.DASHSCOPE_PATH,
                MultimodalEmbeddingClient.endpoint("https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "DASHSCOPE_MM"));
        String full = "https://x.example.com/api/v1/services/embeddings/multimodal-embedding/multimodal-embedding";
        assertEquals(full, MultimodalEmbeddingClient.endpoint(full, "DASHSCOPE_MM"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void vllmBodyUsesChatMessagesWithInstruction() {
        Map<String, Object> body = client.body(target("VLLM_CHAT"), null, "data:image/png;base64,AAA", "AAA", false);
        List<Map<String, Object>> messages = (List<Map<String, Object>>) body.get("messages");
        assertEquals(3, messages.size());
        assertEquals("system", messages.get(0).get("role"));
        List<Map<String, Object>> user = (List<Map<String, Object>>) messages.get(1).get("content");
        assertEquals("image_url", user.get(0).get("type"));
        assertEquals(true, body.get("continue_final_message"));
        Map<String, Object> q = client.body(target("VLLM_CHAT"), "电源键在哪", null, null, true);
        String instruction = (String) ((List<Map<String, Object>>) ((List<Map<String, Object>>) q.get("messages")).get(0).get("content")).get(0).get("text");
        assertEquals(MultimodalEmbeddingClient.QUERY_INSTRUCTION, instruction);
    }

    @Test
    @SuppressWarnings("unchecked")
    void dashscopeAndJinaBodies() {
        Map<String, Object> ds = client.body(target("DASHSCOPE_MM"), null, "data:image/png;base64,AAA", "AAA", false);
        Map<String, Object> input = (Map<String, Object>) ds.get("input");
        assertEquals(List.of(Map.of("image", "data:image/png;base64,AAA")), input.get("contents"));
        Map<String, Object> jina = client.body(target("JINA"), "红色", null, null, true);
        assertEquals(List.of(Map.of("text", "红色")), jina.get("input"));
    }

    @Test
    void parsesAndNormalizes() {
        float[] v = client.parse("{\"data\":[{\"embedding\":[3,4]}]}", "VLLM_CHAT");
        assertEquals(0.6f, v[0], 1e-6);
        assertEquals(0.8f, v[1], 1e-6);
        float[] d = client.parse("{\"output\":{\"embeddings\":[{\"index\":0,\"embedding\":[0,2],\"type\":\"image\"}]}}", "DASHSCOPE_MM");
        assertEquals(1.0f, d[1], 1e-6);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> client.parse("{\"code\":\"InvalidApiKey\",\"message\":\"Invalid API-key provided.\"}", "DASHSCOPE_MM"));
        assertTrue(e.getMessage().contains("InvalidApiKey"), e.getMessage());
    }

    @Test
    void probeAgainstLocalServer() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicReference<String> auth = new java.util.concurrent.atomic.AtomicReference<>();
        server.createContext("/v1/embeddings", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            String vec = req.contains("image_url") ? "[1,0]" : req.contains("红色") ? "[0.9,0.1]" : "[0,1]";
            byte[] out = ("{\"data\":[{\"embedding\":" + vec + "}]}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        try {
            var t = new MultimodalEmbeddingClient.Target("http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "sk-test", Map.of(), "vl-emb", "VLLM_CHAT");
            Map<String, Object> r = client.probe(t);
            assertEquals(true, r.get("success"), String.valueOf(r.get("message")));
            assertEquals(2, r.get("dimension"));
            assertEquals(true, r.get("imageMatch"));
            assertEquals("Bearer sk-test", auth.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void formats() {
        assertNull(MultimodalEmbeddingClient.normalizeFormat(" openai "));
        assertEquals("JINA", MultimodalEmbeddingClient.normalizeFormat("jina"));
        assertThrows(IllegalArgumentException.class, () -> MultimodalEmbeddingClient.normalizeFormat("abc"));
        assertTrue(MultimodalEmbeddingClient.redSquarePng().length > 0);
    }
}
