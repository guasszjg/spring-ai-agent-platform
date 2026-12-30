package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AppUser;
import com.shimeta.model.CreateOpenApiKeyRequest;
import com.shimeta.model.OpenApiKey;
import com.shimeta.model.UpdateOpenApiKeyRequest;
import com.shimeta.model.UserRole;
import com.shimeta.model.UserStatus;
import com.shimeta.repository.AgentRepository;
import com.shimeta.repository.OpenApiKeyRepository;
import com.shimeta.repository.UserRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.security.OpenApiScopes;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class OpenApiKeyService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final OpenApiKeyRepository keyRepository;
    private final UserRepository userRepository;
    private final AgentRepository agentRepository;
    private final AuditRecorder auditRecorder;
    private final OwnerNameResolver ownerNameResolver;

    public OpenApiKeyService(OpenApiKeyRepository keyRepository,
                             UserRepository userRepository,
                             AgentRepository agentRepository,
                             AuditRecorder auditRecorder,
                             OwnerNameResolver ownerNameResolver) {
        this.keyRepository = keyRepository;
        this.userRepository = userRepository;
        this.agentRepository = agentRepository;
        this.auditRecorder = auditRecorder;
        this.ownerNameResolver = ownerNameResolver;
    }

    public static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("无法计算密钥哈希", e);
        }
    }

    public static String generatePlaintext() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return "sk-live-" + HexFormat.of().formatHex(bytes);
    }

    @Transactional(readOnly = true)
    public List<OpenApiKey> listForActor(CurrentActor actor) {
        if (actor == null) {
            return List.of();
        }
        List<OpenApiKey> keys = actor.isSuperAdmin()
                ? keyRepository.findAllByOrderByCreatedAtDesc()
                : keyRepository.findByOwnerIdOrderByCreatedAtDesc(actor.getUserId());
        // 平台自动管理的凭证（分享链接等）不在列表里出现，避免被手动停用、删除或轮换
        return keys.stream().filter(k -> k.getManagedBy() == null).toList();
    }

    /** 平台自动管理的凭证来源：分享链接 */
    public static final String MANAGED_BY_SHARE_LINK = "SHARE_LINK";
    /** 平台自动管理的凭证来源：第三方发布渠道 */
    public static final String MANAGED_BY_PUBLISH_CHANNEL = "PUBLISH_CHANNEL";

    /**
     * 签发一个由平台管理的对话凭证：只有 chat 权限、只能调用这一个智能体。明文不返回也不保存，
     * 只在服务端内部使用（调用时直接构造开放调用上下文），所以不能从外部用它调用开放接口
     */
    @Transactional
    public OpenApiKey createManagedChatKey(String ownerId, String createdBy, Integer issuerAuthVersion,
                                           String agentId, String name, String managedBy) {
        String plaintext = generatePlaintext();
        OpenApiKey key = new OpenApiKey();
        key.setOwnerId(ownerId);
        key.setCreatedBy(createdBy != null ? createdBy : ownerId);
        key.setIssuerAuthVersion(issuerAuthVersion != null ? issuerAuthVersion : 1);
        String safeName = name == null || name.isBlank() ? "平台管理凭证" : name.trim();
        key.setName(safeName.length() > 100 ? safeName.substring(0, 100) : safeName);
        key.setKeyPrefix("managed-" + plaintext.substring(8, 16));
        key.setKeyHash(sha256(plaintext));
        key.setScopes(new ArrayList<>(List.of(OpenApiScopes.CHAT)));
        key.setAgentScope(new ArrayList<>(List.of(agentId)));
        key.setManagedBy(managedBy);
        return keyRepository.save(key);
    }

    /** 作废平台管理的凭证（如重置、删除分享链接时） */
    @Transactional
    public void revokeManaged(String keyId) {
        if (keyId == null) {
            return;
        }
        keyRepository.findById(keyId).filter(k -> k.getManagedBy() != null).ifPresent(k -> {
            k.setStatus("REVOKED");
            k.setRevokedAt(LocalDateTime.now());
            keyRepository.save(k);
        });
    }

    /** 平台管理的凭证当前是否还能用（未被作废） */
    @Transactional(readOnly = true)
    public Optional<OpenApiKey> findUsableManaged(String keyId) {
        if (keyId == null) {
            return Optional.empty();
        }
        return keyRepository.findById(keyId)
                .filter(k -> k.getManagedBy() != null)
                .filter(OpenApiKeyService::isUsable);
    }

    /** 工作流分享链接用的托管凭证：只能调用这一个工作流 */
    @Transactional
    public OpenApiKey createManagedWorkflowKey(String ownerId, String createdBy, Integer issuerAuthVersion,
                                               String workflowId, String name, String managedBy) {
        OpenApiKey key = createManagedChatKey(ownerId, createdBy, issuerAuthVersion, "", name, managedBy);
        key.setScopes(new ArrayList<>(List.of(OpenApiScopes.WORKFLOWS_RUN)));
        key.setAgentScope(new ArrayList<>());
        key.setWorkflowScope(new ArrayList<>(List.of(workflowId)));
        return keyRepository.save(key);
    }

    @Transactional
    public Map<String, Object> create(CreateOpenApiKeyRequest request, CurrentActor actor) {
        if (actor == null || actor.isViewer()) {
            throw new IllegalStateException("无权签发开放凭证");
        }
        String ownerId = request.getOwnerId();
        if (ownerId == null || ownerId.isBlank()) {
            ownerId = actor.getUserId();
        }
        if (!actor.isSuperAdmin() && !ownerId.equals(actor.getUserId())) {
            throw new IllegalStateException("不能替其他开发者签发凭证");
        }
        AppUser owner = userRepository.findById(ownerId)
                .orElseThrow(() -> new IllegalArgumentException("目标开发者不存在"));
        if (!UserStatus.ACTIVE.equals(owner.getStatus()) && !UserStatus.PENDING_PASSWORD.equals(owner.getStatus())) {
            throw new IllegalArgumentException("目标账号未激活，不能签发凭证");
        }
        UserRole ownerRole = UserRole.fromRaw(owner.getRole());
        OpenApiScopes.validateAgainstRole(ownerRole, request.getScopes());
        List<String> agentScope = request.getAgentScope() == null ? new ArrayList<>() : new ArrayList<>(request.getAgentScope());
        List<String> workflowScope = new ArrayList<>(request.getWorkflowScope());
        requireSuperAdminScopes(ownerRole, request.getScopes(), agentScope, workflowScope);
        if (request.getName() == null || request.getName().isBlank()) {
            throw new IllegalArgumentException("请填写凭证名称");
        }

        String plaintext = generatePlaintext();
        OpenApiKey key = new OpenApiKey();
        key.setOwnerId(owner.getId());
        key.setCreatedBy(actor.getUserId());
        key.setIssuerAuthVersion(actor.getAuthVersion());
        key.setName(request.getName().trim());
        key.setKeyPrefix(plaintext.substring(0, Math.min(16, plaintext.length())));
        key.setKeyHash(sha256(plaintext));
        key.setScopes(request.getScopes());
        key.setAgentScope(agentScope);
        key.setWorkflowScope(workflowScope);
        key.setIpAllowlist(request.getIpAllowlist());
        key.setRateLimitRpm(request.getRateLimitRpm());
        key.setDailyTokenQuota(validateQuota(request.getDailyTokenQuota()));
        key.setExpiresAt(parseExpiry(request.getExpiresAt()));
        key = keyRepository.save(key);
        auditRecorder.record("key.create", "API_KEY", key.getId(), "SUCCESS", null, "LOW", key.getKeyPrefix());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("key", toView(key));
        result.put("plaintext", plaintext);
        return result;
    }

    @Transactional
    public Map<String, Object> createChatKeyForAgent(Agent agent, CurrentActor actor) {
        CreateOpenApiKeyRequest request = new CreateOpenApiKeyRequest();
        request.setName((agent.getName() != null ? agent.getName() : "智能体") + " 对话凭证");
        String ownerId = agent.getOwnerId();
        if (ownerId == null || ownerId.isBlank() || "system".equalsIgnoreCase(ownerId)
                || userRepository.findById(ownerId).isEmpty()) {
            ownerId = actor.getUserId();
        }
        request.setOwnerId(ownerId);
        request.setScopes(List.of(OpenApiScopes.CHAT));
        request.setAgentScope(List.of(agent.getId()));
        return create(request, actor);
    }

    /** 能调用该智能体对话的凭证：专属于它的，以及不限智能体范围的；按当前用户可见范围过滤，不含已吊销 */
    public List<Map<String, Object>> credentialsForAgent(Agent agent, CurrentActor actor) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (OpenApiKey key : listForActor(actor)) {
            if (!canChatWith(key, agent.getId()) || "REVOKED".equalsIgnoreCase(key.getStatus())) {
                continue;
            }
            Map<String, Object> view = toView(key);
            view.put("binding", isDedicated(key, agent.getId()) ? "DEDICATED" : "ALL_AGENTS");
            view.put("usable", isUsable(key));
            result.add(view);
        }
        return result;
    }

    /**
     * 调试页「重新生成」：有专属于该智能体、当前用户可管理的启用凭证时轮换它（新 Key 立即生效，旧 Key 进入宽限期），
     * 否则签发一条新的专属对话凭证。返回值统一带 plaintext 与 key。
     */
    @Transactional
    public Map<String, Object> rotateOrIssueForAgent(Agent agent, CurrentActor actor, Integer graceHours) {
        Optional<OpenApiKey> current = listForActor(actor).stream()
                .filter(k -> "ACTIVE".equalsIgnoreCase(k.getStatus()) && isDedicated(k, agent.getId()) && isUsable(k))
                .findFirst();
        if (current.isEmpty()) {
            Map<String, Object> created = createChatKeyForAgent(agent, actor);
            created.put("mode", "ISSUED");
            return created;
        }
        Map<String, Object> rotated = rotate(current.get().getId(), graceHours, actor);
        Map<String, Object> result = new LinkedHashMap<>(rotated);
        result.put("mode", "ROTATED");
        result.put("key", rotated.get("newKey"));
        result.put("plaintext", rotated.get("newPlaintext"));
        return result;
    }

    /** 超级管理员的凭证必须写明能动哪些资源，不能是“全部” */
    private static void requireSuperAdminScopes(UserRole ownerRole, List<String> scopes, List<String> agentScope,
                                                List<String> workflowScope) {
        if (ownerRole != UserRole.SUPER_ADMIN) {
            return;
        }
        boolean workflows = scopes != null && scopes.contains(OpenApiScopes.WORKFLOWS_RUN);
        boolean onlyWorkflows = workflows && scopes.stream().allMatch(x -> OpenApiScopes.WORKFLOWS_RUN.equals(x)
                || OpenApiScopes.CONVERSATIONS_READ.equals(x));
        if (!onlyWorkflows && (agentScope == null || agentScope.isEmpty())) {
            throw new IllegalArgumentException("超级管理员凭证必须限定智能体范围，禁止 agent_scope 为空");
        }
        if (workflows && (workflowScope == null || workflowScope.isEmpty())) {
            throw new IllegalArgumentException("超级管理员凭证必须限定工作流范围");
        }
    }

    private static boolean canChatWith(OpenApiKey key, String agentId) {
        List<String> scopes = key.getScopes() == null ? List.of() : key.getScopes();
        if (!scopes.contains(OpenApiScopes.CHAT)) {
            return false;
        }
        List<String> agentScope = key.getAgentScope();
        return agentScope == null || agentScope.isEmpty() || agentScope.contains(agentId);
    }

    private static boolean isDedicated(OpenApiKey key, String agentId) {
        List<String> agentScope = key.getAgentScope();
        return agentScope != null && agentScope.size() == 1 && agentScope.contains(agentId);
    }

    /** 当前能否通过鉴权：启用且未过期，或轮换中且仍在宽限期内 */
    private static boolean isUsable(OpenApiKey key) {
        LocalDateTime now = LocalDateTime.now();
        if (key.getExpiresAt() != null && now.isAfter(key.getExpiresAt())) {
            return false;
        }
        if ("ROTATING".equalsIgnoreCase(key.getStatus())) {
            return key.getGraceExpiresAt() == null || now.isBefore(key.getGraceExpiresAt());
        }
        return "ACTIVE".equalsIgnoreCase(key.getStatus());
    }

    @Transactional
    public Map<String, Object> rotate(String id, Integer graceHours, CurrentActor actor) {
        if (actor == null || actor.isViewer()) {
            throw new IllegalStateException("无权轮换开放凭证");
        }
        OpenApiKey oldKey = requireOwned(id, actor);
        if ("REVOKED".equalsIgnoreCase(oldKey.getStatus()) || "DISABLED".equalsIgnoreCase(oldKey.getStatus())) {
            throw new IllegalArgumentException("当前凭证不可用，无法进行轮换");
        }

        int hours = (graceHours != null && graceHours > 0) ? graceHours : 24;
        LocalDateTime graceExpiresAt = LocalDateTime.now().plusHours(hours);

        String newPlaintext = generatePlaintext();
        OpenApiKey newKey = new OpenApiKey();
        newKey.setId("oak-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        newKey.setOwnerId(oldKey.getOwnerId());
        newKey.setCreatedBy(actor.getUserId());
        newKey.setIssuerAuthVersion(actor.getAuthVersion());
        newKey.setName(oldKey.getName() + " (轮换)");
        newKey.setKeyPrefix(newPlaintext.substring(0, Math.min(16, newPlaintext.length())));
        newKey.setKeyHash(sha256(newPlaintext));
        newKey.setScopes(new ArrayList<>(oldKey.getScopes()));
        newKey.setAgentScope(new ArrayList<>(oldKey.getAgentScope()));
        newKey.setWorkflowScope(new ArrayList<>(oldKey.getWorkflowScope()));
        newKey.setIpAllowlist(new ArrayList<>(oldKey.getIpAllowlist()));
        newKey.setRateLimitRpm(oldKey.getRateLimitRpm());
        newKey.setDailyTokenQuota(oldKey.getDailyTokenQuota());
        newKey.setStatus("ACTIVE");
        newKey = keyRepository.save(newKey);

        oldKey.setStatus("ROTATING");
        oldKey.setGraceExpiresAt(graceExpiresAt);
        oldKey.setRotatedToKeyId(newKey.getId());
        keyRepository.save(oldKey);

        auditRecorder.record("key.rotate", "API_KEY", oldKey.getId(), "SUCCESS", null, "MEDIUM",
                "轮换至新Key: " + newKey.getKeyPrefix() + "，宽限期 " + hours + " 小时");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("newKey", toView(newKey));
        result.put("newPlaintext", newPlaintext);
        result.put("oldKey", toView(oldKey));
        result.put("graceHours", hours);
        result.put("graceExpiresAt", graceExpiresAt);
        return result;
    }

    /** 平台托管凭证（分享链接）当前绑定的导航起点；没有绑定时为 null */
    @Transactional(readOnly = true)
    public String managedNavigationDevice(String keyId) {
        return keyId == null ? null : keyRepository.findById(keyId).map(OpenApiKey::getNavigationDeviceId).orElse(null);
    }

    /**
     * 给平台托管凭证（分享链接）绑定或解除导航起点：空字符串解除。
     * 只有超级管理员可以设置；权限和链接归属由调用方（分享链接服务）先校验。
     */
    @Transactional
    public void setManagedNavigationDevice(String keyId, String device, CurrentActor actor) {
        if (actor == null || !actor.isSuperAdmin()) throw new IllegalStateException("仅超级管理员可绑定导航起点");
        OpenApiKey key = keyRepository.findById(keyId).orElseThrow(() -> new IllegalArgumentException("分享链接的内部凭证不存在"));
        if (key.getManagedBy() == null) throw new IllegalArgumentException("只能设置平台托管的凭证");
        String value = device == null ? "" : device.strip();
        if (!value.isEmpty() && !value.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("起点限 1 至 64 位字母、数字、下划线或短横线");
        key.setNavigationDeviceId(value.isEmpty() ? null : value);
        keyRepository.save(key);
        auditRecorder.record("key.navigation", "API_KEY", keyId, "SUCCESS", null, "MEDIUM",
                value.isEmpty() ? "分享链接解除导航绑定" : "分享链接导航起点 " + value);
    }

    /** 重置分享链接时把原来的导航起点复制到新的托管凭证上 */
    @Transactional
    public void copyManagedNavigationDevice(String keyId, String device) {
        keyRepository.findById(keyId).filter(k -> k.getManagedBy() != null).ifPresent(k -> {
            k.setNavigationDeviceId(device);
            keyRepository.save(k);
        });
    }

    // Older callers use server-local timestamps. Browser clients send an explicit offset.
    static LocalDateTime parseExpiry(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            var parsed = java.time.format.DateTimeFormatter.ISO_DATE_TIME.parse(value.strip());
            LocalDateTime deadline = parsed.isSupported(java.time.temporal.ChronoField.OFFSET_SECONDS)
                    ? LocalDateTime.ofInstant(java.time.Instant.from(parsed), java.time.ZoneId.systemDefault())
                    : LocalDateTime.from(parsed);
            if (!deadline.isAfter(LocalDateTime.now())) throw new IllegalArgumentException("到期时间必须晚于当前时间");
            return deadline;
        } catch (java.time.DateTimeException e) {
            throw new IllegalArgumentException("到期时间格式无效");
        }
    }

    private static Long validateQuota(Long quota) {
        if (quota != null && (quota < 0 || quota > 9007199254740991L))
            throw new IllegalArgumentException("每日 Token 配额超出范围");
        return quota == null || quota == 0 ? null : quota;
    }

    @Transactional
    public OpenApiKey update(String id, UpdateOpenApiKeyRequest request, CurrentActor actor) {
        if (actor == null || actor.isViewer()) {
            throw new IllegalStateException("无权修改开放凭证");
        }
        OpenApiKey key = requireOwned(id, actor);
        if (!"ACTIVE".equals(key.getStatus()) && !"DISABLED".equals(key.getStatus())) {
            throw new IllegalArgumentException("仅可修改启用或停用凭证的配置");
        }
        AppUser owner = userRepository.findById(key.getOwnerId())
                .orElseThrow(() -> new IllegalArgumentException("凭证所属账号不存在"));
        UserRole ownerRole = UserRole.fromRaw(owner.getRole());

        List<String> changes = new ArrayList<>();
        boolean permissionChanged = false;

        if (request.getName() != null) {
            String name = request.getName().trim();
            if (name.isEmpty()) {
                throw new IllegalArgumentException("请填写凭证名称");
            }
            if (name.length() > 100) {
                throw new IllegalArgumentException("凭证名称不能超过 100 个字符");
            }
            if (!name.equals(key.getName())) {
                changes.add("名称 " + key.getName() + " → " + name);
                key.setName(name);
            }
        }

        if (request.getScopes() != null) {
            List<String> nextScopes = normalizeList(request.getScopes());
            OpenApiScopes.validateAgainstRole(ownerRole, nextScopes);
            List<String> prevScopes = normalizeList(key.getScopes());
            if (!new LinkedHashSet<>(prevScopes).equals(new LinkedHashSet<>(nextScopes))) {
                changes.add("权限 " + prevScopes + " → " + nextScopes);
                permissionChanged = true;
            }
            key.setScopes(nextScopes);
        }

        if (request.getAgentScope() != null) {
            List<String> nextAgents = normalizeList(request.getAgentScope());
            List<String> prevAgents = normalizeList(key.getAgentScope());
            if (!new LinkedHashSet<>(prevAgents).equals(new LinkedHashSet<>(nextAgents))) {
                changes.add("智能体范围 " + (prevAgents.isEmpty() ? "全部" : prevAgents.size() + " 个")
                        + " → " + (nextAgents.isEmpty() ? "全部" : nextAgents.size() + " 个"));
                permissionChanged = true;
            }
            key.setAgentScope(nextAgents);
        }

        if (request.getWorkflowScope() != null) {
            List<String> nextWorkflows = normalizeList(request.getWorkflowScope());
            if (!new LinkedHashSet<>(normalizeList(key.getWorkflowScope())).equals(new LinkedHashSet<>(nextWorkflows))) {
                changes.add("工作流范围 → " + (nextWorkflows.isEmpty() ? "全部" : nextWorkflows.size() + " 个"));
                permissionChanged = true;
            }
            key.setWorkflowScope(nextWorkflows);
        }
        if (request.getAgentScope() != null || request.getWorkflowScope() != null || request.getScopes() != null) {
            requireSuperAdminScopes(ownerRole, key.getScopes(), key.getAgentScope(), key.getWorkflowScope());
        }

        if (request.getDailyTokenQuota() != null) {
            Long nextQuota = validateQuota(request.getDailyTokenQuota());
            Long prevQuota = key.getDailyTokenQuota();
            if (!java.util.Objects.equals(prevQuota, nextQuota)) {
                changes.add("每日 Token 配额 " + (prevQuota == null ? "不限" : prevQuota)
                        + " → " + (nextQuota == null ? "不限" : nextQuota));
                key.setDailyTokenQuota(nextQuota);
            }
        }

        if (request.getExpiresAt() != null && !request.getExpiresAt().isBlank()) {
            String rawExpiry = request.getExpiresAt().trim();
            if (!"keep".equalsIgnoreCase(rawExpiry)) {
                LocalDateTime nextExpiry = "permanent".equalsIgnoreCase(rawExpiry) ? null : parseExpiry(rawExpiry);
                LocalDateTime prevExpiry = key.getExpiresAt();
                if (!java.util.Objects.equals(prevExpiry, nextExpiry)) {
                    changes.add("有效期 " + (prevExpiry == null ? "永久" : prevExpiry)
                            + " → " + (nextExpiry == null ? "永久" : nextExpiry));
                    key.setExpiresAt(nextExpiry);
                }
            }
        }

        OpenApiKey saved = keyRepository.save(key);
        if (!changes.isEmpty()) {
            auditRecorder.record("key.update", "API_KEY", id, "SUCCESS", null,
                    permissionChanged ? "HIGH" : "MEDIUM", String.join("；", changes));
        }
        return saved;
    }

    private static List<String> normalizeList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                deduped.add(v.trim());
            }
        }
        return new ArrayList<>(deduped);
    }

    @Transactional(readOnly = true)
    public Map<String, String> ownerRoles(Collection<String> ownerIds) {
        Map<String, String> map = new HashMap<>();
        if (ownerIds == null || ownerIds.isEmpty()) {
            return map;
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String id : ownerIds) {
            if (id != null && !id.isBlank()) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            return map;
        }
        for (AppUser user : userRepository.findAllById(ids)) {
            map.put(user.getId(), UserRole.fromRaw(user.getRole()).getCode());
        }
        return map;
    }

    @Transactional
    public OpenApiKey updateQuota(String id, Long quota, CurrentActor actor) {
        OpenApiKey key = requireOwned(id, actor);
        if (!"ACTIVE".equals(key.getStatus()) && !"DISABLED".equals(key.getStatus()))
            throw new IllegalArgumentException("仅可修改启用或停用凭证的配额");
        if (quota == null) throw new IllegalArgumentException("请指定每日 Token 配额，0 表示不限额");
        Long before = key.getDailyTokenQuota();
        key.setDailyTokenQuota(validateQuota(quota));
        OpenApiKey saved = keyRepository.save(key);
        auditRecorder.record("key.quota", "API_KEY", id, "SUCCESS", null, "MEDIUM",
                "每日 Token 配额 " + (before == null ? "不限" : before) + " → " +
                (quota == 0 ? "不限" : quota));
        return saved;
    }

    @Transactional
    public OpenApiKey updateExpiry(String id, String value, CurrentActor actor) {
        OpenApiKey key = requireOwned(id, actor);
        if (!"ACTIVE".equals(key.getStatus()) && !"DISABLED".equals(key.getStatus()))
            throw new IllegalArgumentException("仅可修改启用或停用凭证的有效期");
        if (value == null || value.isBlank()) throw new IllegalArgumentException("请选择有效期");
        LocalDateTime deadline = "permanent".equals(value) ? null : parseExpiry(value);
        var before = key.getExpiresAt();
        key.setExpiresAt(deadline);
        OpenApiKey saved = keyRepository.save(key);
        auditRecorder.record("key.expiry", "API_KEY", id, "SUCCESS", null, "MEDIUM",
                "有效期 " + (before == null ? "永久" : before) + " → " + (deadline == null ? "永久" : deadline));
        return saved;
    }

    @Transactional
    public OpenApiKey updateStatus(String id, String status, CurrentActor actor) {
        OpenApiKey key = requireOwned(id, actor);
        String normalized = status != null ? status.trim().toUpperCase() : "";
        if (!"ACTIVE".equals(normalized) && !"DISABLED".equals(normalized) && !"REVOKED".equals(normalized)) {
            throw new IllegalArgumentException("无效状态");
        }
        key.setStatus(normalized);
        if ("REVOKED".equals(normalized)) {
            key.setRevokedAt(LocalDateTime.now());
        }
        OpenApiKey saved = keyRepository.save(key);
        auditRecorder.record("key." + normalized.toLowerCase(), "API_KEY", id, "SUCCESS", null, "MEDIUM", key.getKeyPrefix());
        return saved;
    }

    @Transactional
    public void delete(String id, CurrentActor actor) {
        if (actor == null || actor.isViewer()) {
            throw new IllegalStateException("无权删除开放凭证");
        }
        OpenApiKey key = requireOwned(id, actor);
        keyRepository.delete(key);
        auditRecorder.record("key.delete", "API_KEY", id, "SUCCESS", null, "HIGH", key.getKeyPrefix());
    }

    @Transactional(readOnly = true)
    public Optional<ResolvedKey> resolvePlaintext(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            return Optional.empty();
        }
        Optional<OpenApiKey> stored = keyRepository.findByKeyHash(sha256(plaintext.trim()));
        if (stored.isPresent()) {
            OpenApiKey k = stored.get();
            if ("ROTATING".equals(k.getStatus()) && k.getGraceExpiresAt() != null && LocalDateTime.now().isAfter(k.getGraceExpiresAt())) {
                k.setStatus("REVOKED");
                k.setRevokedAt(LocalDateTime.now());
                keyRepository.save(k);
            }
            return Optional.of(new ResolvedKey(k));
        }
        return Optional.empty();
    }

    @Transactional
    public void touchUsage(OpenApiKey key, String ip) {
        if (key == null || Boolean.TRUE.equals(key.getMigrated()) && key.getId() == null) {
            return;
        }
        if (key.getId() == null) {
            return;
        }
        keyRepository.findById(key.getId()).ifPresent(stored -> {
            stored.setLastUsedAt(LocalDateTime.now());
            stored.setLastUsedIp(ip);
            keyRepository.save(stored);
        });
    }


    public OpenApiKey requireOwned(String id, CurrentActor actor) {
        OpenApiKey key = keyRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("凭证不存在"));
        if (actor == null) {
            throw new IllegalStateException("未登录");
        }
        if (key.getManagedBy() != null) {
            throw new IllegalStateException("该凭证由平台自动管理（例如分享链接），请到对应功能里操作");
        }
        if (!actor.isSuperAdmin() && !key.getOwnerId().equals(actor.getUserId())) {
            throw new IllegalStateException("无权管理该凭证");
        }
        return key;
    }

    public Map<String, Object> toView(OpenApiKey key) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", key.getId());
        map.put("ownerId", key.getOwnerId());
        map.put("ownerUsername", ownerNameResolver.username(key.getOwnerId()));
        map.put("createdBy", key.getCreatedBy());
        map.put("name", key.getName());
        map.put("keyPrefix", key.getKeyPrefix());
        map.put("scopes", key.getScopes());
        map.put("agentScope", key.getAgentScope());
        map.put("workflowScope", key.getWorkflowScope());
        map.put("ipAllowlist", key.getIpAllowlist());
        map.put("rateLimitRpm", key.getRateLimitRpm());
        map.put("dailyTokenQuota", key.getDailyTokenQuota());
        map.put("status", key.getStatus());
        map.put("expiresAt", key.getExpiresAt());
        LocalDateTime effective = key.getExpiresAt();
        var grace = key.getGraceExpiresAt();
        if ("ROTATING".equals(key.getStatus()) && grace != null && (effective == null || grace.isBefore(effective)))
            effective = grace;
        map.put("effectiveExpiryMs", effective == null ? null
                : effective.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());
        map.put("revokedAt", key.getRevokedAt());
        map.put("graceExpiresAt", key.getGraceExpiresAt());
        map.put("rotatedToKeyId", key.getRotatedToKeyId());
        map.put("lastUsedAt", key.getLastUsedAt());
        map.put("lastUsedIp", key.getLastUsedIp());
        map.put("migrated", key.getMigrated());
        map.put("createdAt", key.getCreatedAt());
        return map;
    }

    public record ResolvedKey(OpenApiKey key) {
    }
}
