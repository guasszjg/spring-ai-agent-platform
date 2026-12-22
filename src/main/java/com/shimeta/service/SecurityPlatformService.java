package com.shimeta.service;

import com.shimeta.model.AppUser;
import com.shimeta.model.ClientCredential;
import com.shimeta.model.GuardrailPolicy;
import com.shimeta.model.PageResult;
import com.shimeta.repository.AuditEventRepository;
import com.shimeta.repository.ClientCredentialRepository;
import com.shimeta.repository.ExternalIdentityRepository;
import com.shimeta.repository.GuardrailPolicyRepository;
import com.shimeta.repository.OpenApiKeyRepository;
import com.shimeta.security.CurrentActor;
import com.shimeta.security.OpenApiAuthFilter;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import jakarta.persistence.criteria.Subquery;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class SecurityPlatformService {

    private final OpenApiKeyRepository keyRepository;
    private final ClientCredentialRepository clientRepository;
    private final GuardrailPolicyRepository policyRepository;
    private final AuditEventRepository auditEventRepository;
    private final ExternalIdentityRepository identityRepository;
    private final AuditRecorder auditRecorder;
    private final OwnerNameResolver ownerNameResolver;
    private final GuardrailPolicyService guardrailPolicyService;

    public SecurityPlatformService(OpenApiKeyRepository keyRepository,
                                   ClientCredentialRepository clientRepository,
                                   GuardrailPolicyRepository policyRepository,
                                   AuditEventRepository auditEventRepository,
                                   ExternalIdentityRepository identityRepository,
                                   AuditRecorder auditRecorder,
                                   OwnerNameResolver ownerNameResolver,
                                   GuardrailPolicyService guardrailPolicyService) {
        this.keyRepository = keyRepository;
        this.clientRepository = clientRepository;
        this.policyRepository = policyRepository;
        this.auditEventRepository = auditEventRepository;
        this.identityRepository = identityRepository;
        this.auditRecorder = auditRecorder;
        this.ownerNameResolver = ownerNameResolver;
        this.guardrailPolicyService = guardrailPolicyService;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> overview(CurrentActor actor) {
        LocalDateTime start = LocalDate.now().atStartOfDay();
        boolean admin = actor != null && actor.isSuperAdmin();
        String ownerId = actor != null ? actor.getUserId() : null;
        long activeKeys = admin ? keyRepository.countByStatus("ACTIVE")
                : (ownerId != null ? keyRepository.countByOwnerIdAndStatus(ownerId, "ACTIVE") : 0);
        long activeClients = admin ? clientRepository.countByStatus("ACTIVE")
                : (ownerId != null ? clientRepository.countByOwnerIdAndStatus(ownerId, "ACTIVE") : 0);
        long denied = admin
                ? auditEventRepository.countByOccurredAtAfterAndResult(start, "DENIED")
                : (ownerId != null ? auditEventRepository.countByOwnerIdAndOccurredAtAfterAndResult(ownerId, start, "DENIED") : 0);
        long success = admin
                ? auditEventRepository.countByOccurredAtAfterAndResult(start, "SUCCESS")
                : (ownerId != null ? auditEventRepository.countByOwnerIdAndOccurredAtAfterAndResult(ownerId, start, "SUCCESS") : 0);
        long highRisk = auditEventRepository.countByOccurredAtAfterAndRiskLevel(start, "HIGH");
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("openCallsToday", success + denied);
        map.put("deniedToday", denied);
        map.put("highRiskToday", highRisk);
        map.put("activeKeys", activeKeys);
        map.put("activeClients", activeClients);
        map.put("pendingIdentities", identityRepository.countByStatus("PENDING_SYNC") + identityRepository.countByStatus("SYNC_FAILED"));
        map.put("recentHighRisk", auditEventRepository.findTop10ByRiskLevelOrderByOccurredAtDesc("HIGH"));
        GuardrailPolicy policy = loadPolicy(actor);
        map.put("killSwitch", policy.getKillSwitch());
        map.put("clientPolicy", policy.getClientPolicy());
        return map;
    }

    @Transactional(readOnly = true)
    public GuardrailPolicy loadPolicy(CurrentActor actor) {
        String ownerId = policyOwner(actor);
        return guardrailPolicyService.getEffectivePolicy(ownerId);
    }

    @Transactional
    public GuardrailPolicy savePolicy(GuardrailPolicy incoming, CurrentActor actor) {
        GuardrailPolicy saved = guardrailPolicyService.savePolicy(incoming, actor);
        auditRecorder.record("policy.update", "POLICY", saved.getOwnerId(), "SUCCESS", null, saved.getKillSwitch() ? "HIGH" : "LOW", null);
        return saved;
    }

    @Transactional(readOnly = true)
    public List<ClientCredential> listClients(CurrentActor actor) {
        List<ClientCredential> list;
        if (actor != null && actor.isSuperAdmin()) {
            list = clientRepository.findAllByOrderByUpdatedAtDesc();
        } else {
            list = actor != null ? clientRepository.findByOwnerIdOrderByUpdatedAtDesc(actor.getUserId()) : List.of();
        }
        populateOwnerUsernames(list);
        return list;
    }

    @Transactional(readOnly = true)
    public PageResult<ClientCredential> pageClients(CurrentActor actor, int page, int size, String status, String keyword) {
        int pageNum = Math.max(page, 1);
        int pageSize = Math.min(Math.max(size, 1), 100);
        if (actor == null) {
            return new PageResult<>(List.of(), 0, pageNum, pageSize);
        }
        String normalizedStatus = status != null && !status.isBlank() ? status.trim().toUpperCase(Locale.ROOT) : null;
        String normalizedKeyword = keyword != null && !keyword.isBlank() ? keyword.trim().toLowerCase(Locale.ROOT) : null;
        String ownerKeyword = normalizedKeyword != null && normalizedKeyword.startsWith("@")
                ? normalizedKeyword.substring(1)
                : normalizedKeyword;

        Specification<ClientCredential> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (!actor.isSuperAdmin()) {
                predicates.add(cb.equal(root.get("ownerId"), actor.getUserId()));
            }
            if (normalizedStatus != null) {
                predicates.add(cb.equal(cb.upper(root.get("status")), normalizedStatus));
            }
            if (normalizedKeyword != null) {
                String like = "%" + escapeLike(normalizedKeyword) + "%";
                List<Predicate> keywordOr = new ArrayList<>();
                keywordOr.add(cb.like(cb.lower(cb.coalesce(root.<String>get("clientId"), "")), like, '\\'));
                keywordOr.add(cb.like(cb.lower(cb.coalesce(root.<String>get("label"), "")), like, '\\'));
                keywordOr.add(cb.like(cb.lower(cb.coalesce(root.<String>get("clientType"), "")), like, '\\'));
                keywordOr.add(cb.like(cb.lower(cb.coalesce(root.<String>get("ownerId"), "")), like, '\\'));
                if (ownerKeyword != null && !ownerKeyword.isBlank()) {
                    String ownerLike = "%" + escapeLike(ownerKeyword) + "%";
                    Subquery<String> userSubquery = query.subquery(String.class);
                    Root<AppUser> userRoot = userSubquery.from(AppUser.class);
                    userSubquery.select(userRoot.<String>get("id"))
                            .where(cb.and(
                                    cb.equal(userRoot.get("id"), root.get("ownerId")),
                                    cb.like(cb.lower(cb.coalesce(userRoot.<String>get("username"), "")), ownerLike, '\\')
                            ));
                    keywordOr.add(cb.exists(userSubquery));
                }
                predicates.add(cb.or(keywordOr.toArray(new Predicate[0])));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        Page<ClientCredential> result = clientRepository.findAll(
                spec,
                PageRequest.of(pageNum - 1, pageSize, Sort.by(Sort.Direction.DESC, "updatedAt")));
        List<ClientCredential> records = result.getContent();
        populateOwnerUsernames(records);
        return new PageResult<>(records, result.getTotalElements(), pageNum, pageSize);
    }

    private void populateOwnerUsernames(List<ClientCredential> list) {
        if (list == null || list.isEmpty()) {
            return;
        }
        Map<String, String> names = ownerNameResolver.usernames(
                list.stream().map(ClientCredential::getOwnerId).toList());
        for (ClientCredential client : list) {
            client.setOwnerUsername(OwnerNameResolver.lookup(names, client.getOwnerId()));
        }
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    @Transactional
    public ClientCredential saveClient(ClientCredential incoming, CurrentActor actor) {
        if (actor == null || actor.isViewer()) {
            throw new IllegalStateException("无权管理接入终端");
        }
        String ownerId = incoming.getOwnerId();
        if (ownerId == null || ownerId.isBlank() || !actor.isSuperAdmin()) {
            ownerId = actor.getUserId();
        }
        if (incoming.getClientType() == null || incoming.getClientId() == null) {
            throw new IllegalArgumentException("请填写终端类型和标识");
        }
        String type = incoming.getClientType().trim().toUpperCase();
        String normalized = OpenApiAuthFilter.normalizeClientId(type, incoming.getClientId());
        String hash = OpenApiKeyService.sha256(normalized);
        ClientCredential entity = incoming.getId() != null
                ? clientRepository.findById(incoming.getId()).orElse(new ClientCredential())
                : new ClientCredential();
        if (entity.getId() != null && !actor.isSuperAdmin() && !ownerId.equals(entity.getOwnerId())) {
            throw new IllegalStateException("无权修改他人终端");
        }
        entity.setOwnerId(ownerId);
        entity.setClientType(type);
        entity.setClientId("CUSTOM_KEY".equals(type) && normalized.length() > 8
                ? normalized.substring(0, 4) + "****" + normalized.substring(normalized.length() - 4)
                : normalized);
        entity.setClientIdHash(hash);
        entity.setLabel(incoming.getLabel());
        entity.setAgentScope(incoming.getAgentScope());
        entity.setRateLimitRpm(incoming.getRateLimitRpm());
        entity.setDailyTokenQuota(incoming.getDailyTokenQuota());
        // 编辑已有终端时没传状态就保持原状态：否则编辑一台待审批或已停用的终端会被悄悄启用
        if (incoming.getStatus() != null) {
            entity.setStatus(incoming.getStatus());
        } else if (entity.getStatus() == null || entity.getCreatedAt() == null) {
            entity.setStatus("ACTIVE");
        }
        entity.setExpiresAt(incoming.getExpiresAt());
        entity.setAttributes(incoming.getAttributes());
        ClientCredential saved = clientRepository.save(entity);
        auditRecorder.record("client.save", "CLIENT", saved.getId(), "SUCCESS", null, "LOW", type);
        return saved;
    }

    @Transactional
    public ClientCredential approve(String id, CurrentActor actor) {
        return updateClientStatus(id, "ACTIVE", actor);
    }

    @Transactional
    public ClientCredential updateClientStatus(String id, String status, CurrentActor actor) {
        if (actor == null || actor.isViewer()) {
            throw new IllegalStateException("无权变更终端状态");
        }
        ClientCredential client = clientRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("终端不存在"));
        if (!actor.isSuperAdmin() && !client.getOwnerId().equals(actor.getUserId())) {
            throw new IllegalStateException("无权管理该终端");
        }
        String normalized = status != null ? status.trim().toUpperCase() : "";
        if (!"ACTIVE".equals(normalized) && !"DISABLED".equals(normalized) && !"PENDING".equals(normalized)) {
            throw new IllegalArgumentException("无效状态");
        }
        client.setStatus(normalized);
        ClientCredential saved = clientRepository.save(client);
        auditRecorder.record("client." + normalized.toLowerCase(), "CLIENT", id, "SUCCESS", null, "MEDIUM", client.getClientId());
        return saved;
    }

    @Transactional
    public void deleteClient(String id, CurrentActor actor) {
        ClientCredential client = clientRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("终端不存在"));
        if (actor == null || (!actor.isSuperAdmin() && !client.getOwnerId().equals(actor.getUserId()))) {
            throw new IllegalStateException("无权删除该终端");
        }
        clientRepository.delete(client);
    }

    @Transactional
    public Map<String, Object> batchApprove(List<String> ids, CurrentActor actor) {
        if (actor == null || actor.isViewer()) {
            throw new IllegalStateException("无权批量审批终端");
        }
        if (ids == null || ids.isEmpty()) {
            return Map.of("approvedCount", 0);
        }
        int count = 0;
        for (String id : ids) {
            ClientCredential client = clientRepository.findById(id).orElse(null);
            if (client != null && "PENDING".equalsIgnoreCase(client.getStatus())) {
                if (actor.isSuperAdmin() || client.getOwnerId().equals(actor.getUserId())) {
                    client.setStatus("ACTIVE");
                    clientRepository.save(client);
                    auditRecorder.record("client.active", "CLIENT", id, "SUCCESS", null, "MEDIUM", "批量审批通过: " + client.getClientId());
                    count++;
                }
            }
        }
        return Map.of("approvedCount", count);
    }

    @Transactional(readOnly = true)
    public String exportClientsCsv(CurrentActor actor) {
        List<ClientCredential> list = listClients(actor);
        StringBuilder sb = new StringBuilder();
        sb.append("\uFEFF");
        // 设备管控的新列追加在末尾，旧版导出的文件仍能按原列位置导入
        sb.append("ID,终端类型,终端标识,标签名称,所属开发者,状态,限流RPM,每日Token配额,授权智能体,最近活跃时间,最大输入字符,允许调用时段,总对话次数上限,已用对话次数,每日对话次数上限,今日已用次数,联网总次数上限,联网已用次数,联网每日次数上限,联网今日已用次数\n");
        for (ClientCredential c : list) {
            sb.append(escapeCsv(c.getId())).append(",")
              .append(escapeCsv(c.getClientType())).append(",")
              .append(escapeCsv(c.getClientId())).append(",")
              .append(escapeCsv(c.getLabel())).append(",")
              .append(escapeCsv(c.getOwnerUsername() != null ? c.getOwnerUsername() : c.getOwnerId())).append(",")
              .append(escapeCsv(c.getStatus())).append(",")
              .append(c.getRateLimitRpm() != null ? c.getRateLimitRpm() : "").append(",")
              .append(c.getDailyTokenQuota() != null ? c.getDailyTokenQuota() : "").append(",")
              .append(escapeCsv(c.getAgentScope() != null ? String.join(";", c.getAgentScope()) : "")).append(",")
              .append(c.getLastSeenAt() != null ? c.getLastSeenAt().toString() : "").append(",")
              .append(c.getMaxInputChars() != null ? c.getMaxInputChars() : "").append(",")
              .append(escapeCsv(c.getAllowedHours())).append(",")
              .append(c.getChatCallLimit() != null ? c.getChatCallLimit() : "").append(",")
              .append(c.getChatCallsUsed()).append(",")
              .append(c.getChatDailyLimit() != null ? c.getChatDailyLimit() : "").append(",")
              .append(c.getChatCallsToday()).append(",")
              .append(c.getWebSearchLimit() != null ? c.getWebSearchLimit() : "").append(",")
              .append(c.getWebSearchUsed()).append(",")
              .append(c.getWebSearchDailyLimit() != null ? c.getWebSearchDailyLimit() : "").append(",")
              .append(c.getWebSearchToday()).append("\n");
        }
        return sb.toString();
    }

    @Transactional
    public Map<String, Object> importClientsCsv(String csvContent, CurrentActor actor) {
        if (actor == null || actor.isViewer()) {
            throw new IllegalStateException("无权导入接入终端");
        }
        String ownerId = actor.getUserId();
        if (csvContent == null || csvContent.isBlank()) {
            throw new IllegalArgumentException("CSV 内容不能为空");
        }
        String[] lines = csvContent.split("\\r?\\n");
        int success = 0;
        int failed = 0;
        java.util.List<String> errors = new java.util.ArrayList<>();

        boolean isHeader = true;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (trimmed.startsWith("\uFEFF")) trimmed = trimmed.substring(1).trim();
            if (isHeader) {
                isHeader = false;
                if (trimmed.toLowerCase().contains("type") || trimmed.contains("类型") || trimmed.contains("标识")) {
                    continue;
                }
            }
            String[] cols = trimmed.split(",", -1);
            if (cols.length < 2) {
                failed++;
                errors.add("行格式错误: " + trimmed);
                continue;
            }
            String clientType;
            String clientId;
            String label = "";
            String agentScopeStr = "";
            Integer rpm = null;
            Long quota = null;
            int controlsStart;
            int dailyLimitIndex;
            int webLimitIndex;
            int webDailyIndex;

            java.util.Set<String> validTypes = java.util.Set.of("SN", "MAC", "IMEI", "APP_ID", "CUSTOM_KEY");
            if (cols.length >= 3 && !validTypes.contains(cols[0].trim().toUpperCase()) && validTypes.contains(cols[1].trim().toUpperCase())) {
                // Exported format: ID, 终端类型, 终端标识, 标签名称, 所属开发者, 状态, 限流RPM, 每日Token配额, 授权智能体, 最近活跃时间
                clientType = cols[1].trim().toUpperCase();
                clientId = cols[2].trim();
                if (cols.length > 3) label = cols[3].trim();
                if (cols.length > 6 && !cols[6].trim().isEmpty()) {
                    try { rpm = Integer.parseInt(cols[6].trim()); } catch (Exception ignored) {}
                }
                if (cols.length > 7 && !cols[7].trim().isEmpty()) {
                    try { quota = Long.parseLong(cols[7].trim()); } catch (Exception ignored) {}
                }
                if (cols.length > 8) agentScopeStr = cols[8].trim();
                // 最大输入字符, 允许调用时段, 总对话次数上限, (已用对话次数), 每日对话次数上限, (今日已用次数)；已用次数只导出不导入
                // 联网总次数上限, (联网已用), 联网每日次数上限, (联网今日已用)
                controlsStart = 10;
                dailyLimitIndex = 14;
                webLimitIndex = 16;
                webDailyIndex = 18;
            } else {
                // Standard import format: 终端类型, 终端标识, 标签名称, 授权智能体, 限流RPM, 每日Token配额
                clientType = cols[0].trim().toUpperCase();
                clientId = cols[1].trim();
                if (cols.length > 2) label = cols[2].trim();
                if (cols.length > 3) agentScopeStr = cols[3].trim();
                if (cols.length > 4 && !cols[4].trim().isEmpty()) {
                    try { rpm = Integer.parseInt(cols[4].trim()); } catch (Exception ignored) {}
                }
                if (cols.length > 5 && !cols[5].trim().isEmpty()) {
                    try { quota = Long.parseLong(cols[5].trim()); } catch (Exception ignored) {}
                }
                // 最大输入字符, 允许调用时段, 总对话次数上限, 每日对话次数上限, 联网总次数上限, 联网每日次数上限
                controlsStart = 6;
                dailyLimitIndex = 9;
                webLimitIndex = 10;
                webDailyIndex = 11;
            }

            try {
                // 设备管控列：留空表示不限；填了但不是数字或格式不对，整行失败并提示原因
                ClientControlsService.ClientControls controls = ClientControlsService.normalize(
                        new ClientControlsService.ClientControls(rpm, quota,
                                csvInt(cols, controlsStart, "最大输入字符"),
                                cols.length > controlsStart + 1 ? cols[controlsStart + 1].trim() : null,
                                csvLong(cols, controlsStart + 2, "总对话次数上限"),
                                csvLong(cols, dailyLimitIndex, "每日对话次数上限"),
                                csvLong(cols, webLimitIndex, "联网总次数上限"),
                                csvLong(cols, webDailyIndex, "联网每日次数上限")));
                rpm = controls.rateLimitRpm();
                quota = controls.dailyTokenQuota();
                ClientCredential item = new ClientCredential();
                item.setOwnerId(ownerId);
                item.setClientType(clientType);
                item.setClientId(clientId);
                item.setLabel(label.isBlank() ? null : label);
                item.setRateLimitRpm(rpm);
                item.setDailyTokenQuota(quota);
                if (!agentScopeStr.isBlank()) {
                    item.setAgentScope(java.util.List.of(agentScopeStr.split(";")));
                }
                ClientCredential saved = saveClient(item, actor);
                if (controls.maxInputChars() != null || controls.allowedHours() != null
                        || controls.chatCallLimit() != null || controls.chatDailyLimit() != null
                        || controls.webSearchLimit() != null || controls.webSearchDailyLimit() != null) {
                    saved.setMaxInputChars(controls.maxInputChars());
                    saved.setAllowedHours(controls.allowedHours());
                    saved.setChatCallLimit(controls.chatCallLimit());
                    saved.setChatDailyLimit(controls.chatDailyLimit());
                    saved.setWebSearchLimit(controls.webSearchLimit());
                    saved.setWebSearchDailyLimit(controls.webSearchDailyLimit());
                    clientRepository.save(saved);
                }
                success++;
            } catch (Exception e) {
                failed++;
                errors.add(clientId + ": " + e.getMessage());
            }
        }
        return Map.of("total", success + failed, "imported", success, "failed", failed, "errors", errors);
    }

    @Transactional(readOnly = true)
    public String exportAuditEventsCsv(CurrentActor actor, String riskLevel, String result) {
        List<com.shimeta.model.AuditEvent> list;
        if (actor != null && actor.isSuperAdmin()) {
            list = auditEventRepository.findAllByOrderByOccurredAtDesc();
        } else {
            String ownerId = actor != null ? actor.getUserId() : "";
            list = auditEventRepository.findByOwnerIdOrderByOccurredAtDesc(ownerId);
        }
        if (riskLevel != null && !riskLevel.isBlank()) {
            list = list.stream().filter(e -> riskLevel.equalsIgnoreCase(e.getRiskLevel())).toList();
        }
        if (result != null && !result.isBlank()) {
            list = list.stream().filter(e -> result.equalsIgnoreCase(e.getResult())).toList();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("\uFEFF");
        sb.append("事件ID,发生时间,主体类型,主体用户,API_Key,终端ID,行为,资源类型,资源ID,结果,风险等级,原因码,客户端IP,请求ID\n");
        for (com.shimeta.model.AuditEvent e : list) {
            sb.append(escapeCsv(e.getId())).append(",")
              .append(e.getOccurredAt() != null ? e.getOccurredAt().toString() : "").append(",")
              .append(escapeCsv(e.getActorType())).append(",")
              .append(escapeCsv(e.getActorUserId())).append(",")
              .append(escapeCsv(e.getApiKeyId())).append(",")
              .append(escapeCsv(e.getClientCredentialId())).append(",")
              .append(escapeCsv(e.getAction())).append(",")
              .append(escapeCsv(e.getResourceType())).append(",")
              .append(escapeCsv(e.getResourceId())).append(",")
              .append(escapeCsv(e.getResult())).append(",")
              .append(escapeCsv(e.getRiskLevel())).append(",")
              .append(escapeCsv(e.getReasonCode())).append(",")
              .append(escapeCsv(e.getClientIp())).append(",")
              .append(escapeCsv(e.getRequestId())).append("\n");
        }
        return sb.toString();
    }

    private static String escapeCsv(String value) {
        if (value == null) return "";
        if (value.contains(",") || value.contains("\"") || value.contains("\n")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    /** CSV 第 index 列的整数；列不存在或留空返回 null，填了非数字抛 IllegalArgumentException */
    private static Integer csvInt(String[] cols, int index, String label) {
        Long v = csvLong(cols, index, label);
        if (v != null && (v > Integer.MAX_VALUE || v < Integer.MIN_VALUE)) {
            throw new IllegalArgumentException(label + "数值过大：" + v);
        }
        return v != null ? v.intValue() : null;
    }

    private static Long csvLong(String[] cols, int index, String label) {
        if (cols.length <= index || cols[index].trim().isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(cols[index].trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + "应为整数，实际为「" + cols[index].trim() + "」");
        }
    }

    private String policyOwner(CurrentActor actor) {
        if (actor == null) {
            return "GLOBAL";
        }
        return actor.isSuperAdmin() ? "GLOBAL" : actor.getUserId();
    }
}
