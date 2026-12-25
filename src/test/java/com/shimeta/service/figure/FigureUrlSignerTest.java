package com.shimeta.service.figure;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FigureUrlSignerTest {

    private static Map<String, String> query(String url) {
        Map<String, String> m = new HashMap<>();
        for (String kv : URI.create("http://x" + url).getQuery().split("&")) {
            int i = kv.indexOf('=');
            m.put(kv.substring(0, i), kv.substring(i + 1));
        }
        return m;
    }

    @Test
    void signatureBindsFigureAndKey() {
        FigureUrlSigner s = new FigureUrlSigner("test-secret", 1);
        Map<String, String> q = query(s.contentUrl("fig-1"));
        long exp = Long.parseLong(q.get("exp"));
        assertTrue(s.verify("fig-1", exp, q.get("sig")));
        assertFalse(s.verify("fig-2", exp, q.get("sig")));
        assertFalse(s.verify("fig-1", exp + 1, q.get("sig")));

        Map<String, String> k = query(s.thumbnailUrl("fig-1", "key-9"));
        long exp2 = Long.parseLong(k.get("exp"));
        assertTrue(s.verify("fig-1", exp2, "key-9", k.get("sig")));
        // 去掉或换掉凭证都不行
        assertFalse(s.verify("fig-1", exp2, k.get("sig")));
        assertFalse(s.verify("fig-1", exp2, "key-8", k.get("sig")));
    }

    @Test
    void expiredIsRejected() {
        FigureUrlSigner s = new FigureUrlSigner("test-secret", 1);
        long past = System.currentTimeMillis() / 1000 - 10;
        assertFalse(s.verify("fig-1", past, s.sign("fig-1", past)));
    }
}
