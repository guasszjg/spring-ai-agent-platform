package com.shimeta.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话变量：按会话键存在服务端，到期自动失效。最多 20 个变量，单个不超过 8 KB。
 * 没有数据库（单元测试）时放内存。
 */
@Component
public class WorkflowSessions {

    public static final int DEFAULT_MINUTES = 10;
    static final int MAX_VARIABLES = 20;
    static final int MAX_VALUE = 8192;

    private final WorkflowSessionRepository repository;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, WorkflowSession> memory = new ConcurrentHashMap<>();

    public WorkflowSessions() {
        this.repository = null;
    }

    @Autowired
    public WorkflowSessions(WorkflowSessionRepository repository) {
        this.repository = repository;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> read(String key) {
        String id = id(key);
        WorkflowSession row = repository == null ? memory.get(id) : repository.findById(id).orElse(null);
        if (row == null || row.getExpiresAt().isBefore(LocalDateTime.now())) {
            return new LinkedHashMap<>();
        }
        try {
            return json.readValue(row.getData(), LinkedHashMap.class);
        } catch (JsonProcessingException e) {
            return new LinkedHashMap<>();
        }
    }

    /** value 为 null 表示清掉这个变量 */
    public void write(String key, String name, Object value, int minutes) {
        Map<String, Object> variables = read(key);
        if (value == null) {
            variables.remove(name);
        } else {
            if (!variables.containsKey(name) && variables.size() >= MAX_VARIABLES) {
                throw new IllegalStateException("一个会话最多记 " + MAX_VARIABLES + " 个变量");
            }
            if (text(value).length() > MAX_VALUE) {
                throw new IllegalStateException("变量 " + name + " 太大，记不下");
            }
            variables.put(name, value);
        }
        String id = id(key);
        LocalDateTime now = LocalDateTime.now();
        WorkflowSession row = new WorkflowSession(id, text(variables),
                now.plusMinutes(Math.max(1, Math.min(60, minutes))));
        if (repository == null) {
            memory.values().removeIf(s -> s.getExpiresAt().isBefore(now));
            memory.put(id, row);
        } else {
            repository.deleteExpired(now);
            repository.save(row);
        }
    }

    private String text(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("变量存不下来", e);
        }
    }

    private static String id(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
