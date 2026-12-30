package com.shimeta.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.config.SecretCrypto;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 工作流环境变量。密钥只给 HTTP 节点用，读给页面时不返回值。调用方负责先校验工作流权限。 */
@Service
public class WorkflowEnvService {

    static final int MAX = 30;
    static final int MAX_VALUE = 2000;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,40}");

    public record Var(String name, String value, boolean secret) {
    }

    /** 页面看到的：密钥的值不返回，只说有没有 */
    public record View(String name, String value, boolean secret, boolean hasValue) {
    }

    public record Env(Map<String, String> plain, Map<String, String> secrets) {
        public static final Env EMPTY = new Env(Map.of(), Map.of());
    }

    private final WorkflowEnvRepository repository;
    private final SecretCrypto crypto;
    private final ObjectMapper json = new ObjectMapper();

    public WorkflowEnvService(WorkflowEnvRepository repository, SecretCrypto crypto) {
        this.repository = repository;
        this.crypto = crypto;
    }

    private List<Var> load(String workflowId) {
        return repository.findById(workflowId).map(r -> {
            try {
                return json.readValue(crypto.decrypt(r.getDataCipher()), new TypeReference<List<Var>>() {
                });
            } catch (JsonProcessingException e) {
                return List.<Var>of();
            }
        }).orElse(List.of());
    }

    public List<View> view(String workflowId) {
        return load(workflowId).stream()
                .map(v -> new View(v.name(), v.secret() ? "" : v.value(), v.secret(),
                        v.value() != null && !v.value().isEmpty()))
                .toList();
    }

    public Env env(String workflowId) {
        Map<String, String> plain = new LinkedHashMap<>();
        Map<String, String> secrets = new LinkedHashMap<>();
        load(workflowId).forEach(v -> (v.secret() ? secrets : plain).put(v.name(), v.value() == null ? "" : v.value()));
        return new Env(plain, secrets);
    }

    /** 整份覆盖；密钥的值留空表示沿用原来的 */
    public List<View> save(String workflowId, List<Var> vars) {
        List<Var> incoming = vars == null ? List.of() : vars;
        if (incoming.size() > MAX) {
            throw new IllegalArgumentException("环境变量最多 " + MAX + " 个");
        }
        Map<String, Var> old = new LinkedHashMap<>();
        load(workflowId).forEach(v -> old.put(v.name(), v));
        Set<String> names = new HashSet<>();
        List<Var> next = new ArrayList<>();
        for (Var v : incoming) {
            String name = v.name() == null ? "" : v.name().strip();
            if (!NAME.matcher(name).matches() || !names.add(name)) {
                throw new IllegalArgumentException("变量名要是不重复的字母、数字或下划线：" + name);
            }
            String value = v.value() == null ? "" : v.value();
            Var previous = old.get(name);
            if (v.secret() && value.isEmpty() && previous != null && previous.secret()) {
                value = previous.value();
            }
            if (value.length() > MAX_VALUE) {
                throw new IllegalArgumentException("变量 " + name + " 的值最多 " + MAX_VALUE + " 字");
            }
            next.add(new Var(name, value, v.secret()));
        }
        try {
            repository.save(new WorkflowEnvRecord(workflowId, crypto.encrypt(json.writeValueAsString(next))));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("环境变量保存失败", e);
        }
        return view(workflowId);
    }
}
