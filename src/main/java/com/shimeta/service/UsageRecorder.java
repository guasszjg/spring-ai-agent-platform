package com.shimeta.service;

import com.shimeta.model.ClientCredential;
import com.shimeta.model.OpenApiCallLog;
import com.shimeta.model.PageResult;
import com.shimeta.model.UsageDaily;
import com.shimeta.repository.ClientCredentialRepository;
import com.shimeta.repository.OpenApiCallLogRepository;
import com.shimeta.repository.UsageDailyRepository;
import com.shimeta.security.OpenApiContext;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class UsageRecorder {

    private static final Logger log = LoggerFactory.getLogger(UsageRecorder.class);

    private final OpenApiCallLogRepository callLogRepository;
    private final UsageDailyRepository usageDailyRepository;
    private ClientCredentialRepository clientCredentialRepository;

    public UsageRecorder(OpenApiCallLogRepository callLogRepository, UsageDailyRepository usageDailyRepository) {
        this.callLogRepository = callLogRepository;
        this.usageDailyRepository = usageDailyRepository;
    }

    @Autowired(required = false)
    public void setClientCredentialRepository(ClientCredentialRepository clientCredentialRepository) {
        this.clientCredentialRepository = clientCredentialRepository;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(String endpoint, String agentId, String conversationId, int httpStatus,
                       String denyReason, int latencyMs, int promptTokens, int completionTokens, String model) {
        OpenApiContext ctx = OpenApiContext.get();
        if (ctx == null || ctx.getOwner() == null) {
            return;
        }
        String ownerId = ctx.getOwner().getId();
        String keyId = ctx.getKey() != null ? ctx.getKey().getId() : "";
        String clientId = ctx.getClient() != null ? ctx.getClient().getId() : "";
        String endUser = ctx.getEndUser();
        String ip = ctx.getIp();
        String requestId = ctx.getRequestId();

        try {
            // 1. 保存调用明细日志
            OpenApiCallLog callLog = new OpenApiCallLog();
            callLog.setTs(LocalDateTime.now());
            callLog.setOwnerId(ownerId);
            callLog.setApiKeyId(keyId);
            callLog.setClientCredentialId(clientId);
            callLog.setEndUser(endUser);
            callLog.setAgentId(agentId != null ? agentId : "");
            callLog.setConversationId(conversationId);
            callLog.setEndpoint(endpoint);
            callLog.setHttpStatus(httpStatus);
            callLog.setDenyReason(denyReason);
            callLog.setLatencyMs(latencyMs);
            callLog.setPromptTokens(promptTokens);
            callLog.setCompletionTokens(completionTokens);
            callLog.setModel(model);
            callLog.setIp(ip);
            callLog.setRequestId(requestId);
            callLogRepository.save(callLog);

            // 2. 累加多维用量事实表
            LocalDate today = LocalDate.now();
            String recordId = UsageDaily.buildId(today, ownerId, agentId, keyId, clientId);
            UsageDaily daily = usageDailyRepository.findById(recordId).orElseGet(() -> {
                UsageDaily d = new UsageDaily();
                d.setId(recordId);
                d.setStatDate(today);
                d.setOwnerId(ownerId);
                d.setAgentId(agentId != null ? agentId : "");
                d.setApiKeyId(keyId);
                d.setClientCredentialId(clientId);
                return d;
            });

            daily.setCalls(daily.getCalls() + 1);
            if (endpoint != null && endpoint.contains("chat")) {
                daily.setChatCalls(daily.getChatCalls() + 1);
                daily.setMessages(daily.getMessages() + (httpStatus == 200 ? 2 : 1));
            }
            daily.setPromptTokens(daily.getPromptTokens() + Math.max(0, promptTokens));
            daily.setCompletionTokens(daily.getCompletionTokens() + Math.max(0, completionTokens));
            daily.setLatencySumMs(daily.getLatencySumMs() + Math.max(0, latencyMs));

            if (httpStatus == 403 || httpStatus == 422 || httpStatus == 429) {
                daily.setDenied(daily.getDenied() + 1);
            } else if (httpStatus >= 400) {
                daily.setErrors(daily.getErrors() + 1);
            }

            usageDailyRepository.save(daily);
        } catch (Exception e) {
            log.warn("Failed to record open api usage: {}", e.getMessage());
        }
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getSummary(String ownerId, LocalDate from, LocalDate to) {
        Object[] raw = (ownerId != null && !ownerId.isBlank())
                ? usageDailyRepository.getAggregatedSummary(ownerId, from, to)
                : usageDailyRepository.getAggregatedSummaryAll(from, to);
        Map<String, Object> summary = new LinkedHashMap<>();
        if (raw != null && raw.length > 0 && raw[0] instanceof Object[] arr) {
            summary.put("calls", arr[0]);
            summary.put("chatCalls", arr[1]);
            summary.put("messages", arr[2]);
            summary.put("promptTokens", arr[3]);
            summary.put("completionTokens", arr[4]);
            summary.put("denied", arr[5]);
            summary.put("errors", arr[6]);
            summary.put("latencySumMs", arr[7]);
        } else {
            summary.put("calls", 0);
            summary.put("chatCalls", 0);
            summary.put("messages", 0);
            summary.put("promptTokens", 0);
            summary.put("completionTokens", 0);
            summary.put("denied", 0);
            summary.put("errors", 0);
            summary.put("latencySumMs", 0);
        }
        return summary;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getSummary(String ownerId, LocalDate from, LocalDate to,
                                          String agentId, String clientType, String clientKeyword) {
        if (isBlank(agentId) && isBlank(clientType) && isBlank(clientKeyword)) {
            return getSummary(ownerId, from, to);
        }
        List<UsageDaily> rows = getDailyList(ownerId, from, to, agentId, clientType, clientKeyword);
        long calls = 0, chatCalls = 0, messages = 0, promptTokens = 0, completionTokens = 0, denied = 0, errors = 0, latencySumMs = 0;
        for (UsageDaily d : rows) {
            calls += d.getCalls();
            chatCalls += d.getChatCalls();
            messages += d.getMessages();
            promptTokens += d.getPromptTokens();
            completionTokens += d.getCompletionTokens();
            denied += d.getDenied();
            errors += d.getErrors();
            latencySumMs += d.getLatencySumMs();
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("calls", calls);
        summary.put("chatCalls", chatCalls);
        summary.put("messages", messages);
        summary.put("promptTokens", promptTokens);
        summary.put("completionTokens", completionTokens);
        summary.put("denied", denied);
        summary.put("errors", errors);
        summary.put("latencySumMs", latencySumMs);
        return summary;
    }

    @Transactional(readOnly = true)
    public List<UsageDaily> getDailyList(String ownerId, LocalDate from, LocalDate to) {
        return (ownerId != null && !ownerId.isBlank())
                ? usageDailyRepository.findByOwnerIdAndStatDateBetweenOrderByStatDateDesc(ownerId, from, to)
                : usageDailyRepository.findByStatDateBetweenOrderByStatDateDesc(from, to);
    }

    @Transactional(readOnly = true)
    public List<UsageDaily> getDailyList(String ownerId, LocalDate from, LocalDate to,
                                         String agentId, String clientType, String clientKeyword) {
        List<UsageDaily> base = getDailyList(ownerId, from, to);
        if (isBlank(agentId) && isBlank(clientType) && isBlank(clientKeyword)) {
            return base;
        }
        String agentNeedle = isBlank(agentId) ? null : agentId.trim().toLowerCase(Locale.ROOT);
        ClientFilter clientFilter = resolveClientFilter(ownerId, clientType, clientKeyword);
        if (clientFilter.isActive() && clientFilter.matchesNothing()) {
            return List.of();
        }
        List<UsageDaily> filtered = new ArrayList<>();
        for (UsageDaily row : base) {
            if (agentNeedle != null) {
                String rowAgent = row.getAgentId() == null ? "" : row.getAgentId().toLowerCase(Locale.ROOT);
                if (!rowAgent.contains(agentNeedle)) {
                    continue;
                }
            }
            if (!clientFilter.matches(row.getClientCredentialId())) {
                continue;
            }
            filtered.add(row);
        }
        return filtered;
    }

    @Transactional(readOnly = true)
    public PageResult<OpenApiCallLog> getCallLogs(String ownerId, LocalDate from, LocalDate to,
                                                  String agentId, String clientType, String clientKeyword,
                                                  int pageNum, int pageSize) {
        ClientFilter clientFilter = resolveClientFilter(ownerId, clientType, clientKeyword);
        if (clientFilter.isActive() && clientFilter.matchesNothing()) {
            return new PageResult<>(List.of(), 0L, pageNum, pageSize);
        }
        String agentNeedle = isBlank(agentId) ? null : agentId.trim().toLowerCase(Locale.ROOT);
        LocalDateTime startTs = from != null ? from.atStartOfDay() : null;
        LocalDateTime endExclusiveTs = to != null ? to.plusDays(1).atStartOfDay() : null;

        Specification<OpenApiCallLog> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (!isBlank(ownerId)) {
                predicates.add(cb.equal(root.get("ownerId"), ownerId));
            }
            if (startTs != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("ts"), startTs));
            }
            if (endExclusiveTs != null) {
                predicates.add(cb.lessThan(root.get("ts"), endExclusiveTs));
            }
            if (agentNeedle != null) {
                predicates.add(cb.like(cb.lower(cb.coalesce(root.get("agentId"), "")), "%" + agentNeedle + "%"));
            }
            if (clientFilter.isActive()) {
                List<Predicate> clientOrs = new ArrayList<>();
                if (!clientFilter.matchedIds().isEmpty()) {
                    clientOrs.add(root.get("clientCredentialId").in(clientFilter.matchedIds()));
                }
                if (clientFilter.rawIdKeyword() != null) {
                    clientOrs.add(cb.like(cb.lower(cb.coalesce(root.get("clientCredentialId"), "")),
                            "%" + clientFilter.rawIdKeyword() + "%"));
                }
                predicates.add(cb.or(clientOrs.toArray(new Predicate[0])));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        PageRequest pr = PageRequest.of(pageNum - 1, pageSize, Sort.by(Sort.Direction.DESC, "ts"));
        Page<OpenApiCallLog> result = callLogRepository.findAll(spec, pr);
        return new PageResult<>(result.getContent(), result.getTotalElements(), pageNum, pageSize);
    }

    private ClientFilter resolveClientFilter(String ownerId, String clientType, String clientKeyword) {
        boolean hasType = !isBlank(clientType);
        boolean hasKw = !isBlank(clientKeyword);
        if (!hasType && !hasKw) {
            return ClientFilter.INACTIVE;
        }
        String typeNorm = hasType ? clientType.trim().toUpperCase(Locale.ROOT) : null;
        String kwLower = hasKw ? clientKeyword.trim().toLowerCase(Locale.ROOT) : null;
        String kwCompact = hasKw ? stripSeparators(kwLower) : null;

        Set<String> matchedIds = new LinkedHashSet<>();
        if (clientCredentialRepository != null) {
            List<ClientCredential> allClients = !isBlank(ownerId)
                    ? clientCredentialRepository.findByOwnerIdOrderByUpdatedAtDesc(ownerId)
                    : clientCredentialRepository.findAllByOrderByUpdatedAtDesc();
            for (ClientCredential c : allClients) {
                if (c == null || isBlank(c.getId())) {
                    continue;
                }
                if (typeNorm != null) {
                    String ct = c.getClientType() == null ? "" : c.getClientType().trim().toUpperCase(Locale.ROOT);
                    if (!typeNorm.equals(ct)) {
                        continue;
                    }
                }
                if (kwLower != null && !matchesClientCredential(c, kwLower, kwCompact)) {
                    continue;
                }
                matchedIds.add(c.getId());
            }
        }
        // 未限定终端类型时，同时允许直接按 clientCredentialId 子串匹配（兼容已删除或原始终端 ID）
        String rawIdKw = (!hasType && kwLower != null) ? kwLower : null;
        return new ClientFilter(true, matchedIds, rawIdKw);
    }

    private static boolean matchesClientCredential(ClientCredential c, String kwLower, String kwCompact) {
        String id = c.getId() == null ? "" : c.getId().toLowerCase(Locale.ROOT);
        String cid = c.getClientId() == null ? "" : c.getClientId().toLowerCase(Locale.ROOT);
        String label = c.getLabel() == null ? "" : c.getLabel().toLowerCase(Locale.ROOT);
        if (id.contains(kwLower) || cid.contains(kwLower) || label.contains(kwLower)) {
            return true;
        }
        if (kwCompact != null && !kwCompact.isEmpty()) {
            return stripSeparators(cid).contains(kwCompact);
        }
        return false;
    }

    private static String stripSeparators(String s) {
        return s == null ? "" : s.replaceAll("[:\\-\\s_]+", "");
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private record ClientFilter(boolean isActive, Set<String> matchedIds, String rawIdKeyword) {
        static final ClientFilter INACTIVE = new ClientFilter(false, Set.of(), null);

        boolean matchesNothing() {
            return isActive && matchedIds.isEmpty() && rawIdKeyword == null;
        }

        boolean matches(String clientCredentialId) {
            if (!isActive) {
                return true;
            }
            if (clientCredentialId == null || clientCredentialId.isBlank()) {
                return false;
            }
            if (matchedIds.contains(clientCredentialId)) {
                return true;
            }
            return rawIdKeyword != null && clientCredentialId.toLowerCase(Locale.ROOT).contains(rawIdKeyword);
        }
    }
}
