package com.shimeta.service;

import com.shimeta.model.ClientCredential;
import com.shimeta.repository.ClientCredentialRepository;
import com.shimeta.security.CurrentActor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

/** 接入终端「设备管控」的设置：只有已启用的终端可以设置；字段为空表示不限 / 跟随护栏策略 */
@Service
public class ClientControlsService {

    static final int MAX_RPM = 100_000;
    static final int MAX_INPUT_CHARS = 100_000;

    public record ClientControls(Integer rateLimitRpm, Long dailyTokenQuota, Integer maxInputChars,
                                 String allowedHours, Long chatCallLimit, Long chatDailyLimit,
                                 Long webSearchLimit, Long webSearchDailyLimit) {
    }

    /** 清零哪个计数：对话总次数 / 对话今日次数 / 联网总次数 / 联网今日次数，互不影响 */
    public enum ResetScope { TOTAL, DAILY, WEB_TOTAL, WEB_DAILY }

    private final ClientCredentialRepository clientRepository;
    private final AuditRecorder auditRecorder;

    public ClientControlsService(ClientCredentialRepository clientRepository, AuditRecorder auditRecorder) {
        this.clientRepository = clientRepository;
        this.auditRecorder = auditRecorder;
    }

    @Transactional
    public ClientCredential update(String id, ClientControls controls, CurrentActor actor) {
        ClientCredential client = requireManageable(id, actor);
        if (!"ACTIVE".equalsIgnoreCase(client.getStatus())) {
            throw new IllegalArgumentException("只有已启用的终端可以设置设备管控，请先批准或启用该终端");
        }
        if (controls == null) {
            throw new IllegalArgumentException("缺少设备管控设置");
        }
        ClientControls normalized = normalize(controls);

        String before = summary(client);
        client.setRateLimitRpm(normalized.rateLimitRpm());
        client.setDailyTokenQuota(normalized.dailyTokenQuota());
        client.setMaxInputChars(normalized.maxInputChars());
        client.setAllowedHours(normalized.allowedHours());
        client.setChatCallLimit(normalized.chatCallLimit());
        client.setChatDailyLimit(normalized.chatDailyLimit());
        client.setWebSearchLimit(normalized.webSearchLimit());
        client.setWebSearchDailyLimit(normalized.webSearchDailyLimit());
        ClientCredential saved = clientRepository.save(client);
        auditRecorder.record("client.controls", "CLIENT", id, "SUCCESS", null, "MEDIUM",
                client.getClientId() + " " + before + " -> " + summary(saved));
        return saved;
    }

    /** 已用对话次数清零：TOTAL 清零总次数（记录清零时间），DAILY 只清零今日次数 */
    @Transactional
    public ClientCredential resetCalls(String id, ResetScope scope, CurrentActor actor) {
        ClientCredential client = requireManageable(id, actor);
        if (scope == ResetScope.WEB_DAILY) {
            long used = client.getWebSearchToday();
            clientRepository.resetDailyWebSearch(id);
            auditRecorder.record("client.web_search_reset", "CLIENT", id, "SUCCESS", null, "MEDIUM",
                    client.getClientId() + " today=" + used + " -> 0");
            client.setWebSearchDailyUsed(0L);
            return client;
        }
        if (scope == ResetScope.WEB_TOTAL) {
            long used = client.getWebSearchUsed();
            LocalDateTime now = LocalDateTime.now();
            clientRepository.resetWebSearch(id, now);
            auditRecorder.record("client.web_search_reset", "CLIENT", id, "SUCCESS", null, "MEDIUM",
                    client.getClientId() + " used=" + used + " -> 0");
            client.setWebSearchUsed(0L);
            client.setWebSearchResetAt(now);
            return client;
        }
        if (scope == ResetScope.DAILY) {
            long used = client.getChatCallsToday();
            clientRepository.resetDailyChatCalls(id);
            auditRecorder.record("client.calls_reset", "CLIENT", id, "SUCCESS", null, "MEDIUM",
                    client.getClientId() + " today=" + used + " -> 0");
            client.setChatDailyUsed(0L);
            return client;
        }
        long used = client.getChatCallsUsed();
        LocalDateTime now = LocalDateTime.now();
        clientRepository.resetChatCalls(id, now);
        auditRecorder.record("client.calls_reset", "CLIENT", id, "SUCCESS", null, "MEDIUM",
                client.getClientId() + " used=" + used + " -> 0");
        client.setChatCallsUsed(0L);
        client.setChatCallsResetAt(now);
        return client;
    }

    private ClientCredential requireManageable(String id, CurrentActor actor) {
        if (actor == null || actor.isViewer()) {
            throw new IllegalStateException("无权管理接入终端");
        }
        ClientCredential client = clientRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("终端不存在"));
        if (!actor.isSuperAdmin() && !client.getOwnerId().equals(actor.getUserId())) {
            throw new IllegalStateException("无权管理该终端");
        }
        return client;
    }

    /** 校验并规整设备管控设置：0 或空表示不限（null），负数、超上限、时段格式不对时抛 IllegalArgumentException。弹窗和 CSV 导入共用 */
    public static ClientControls normalize(ClientControls controls) {
        Integer rpm = positiveOrNull(controls.rateLimitRpm(), "每分钟请求数");
        if (rpm != null && rpm > MAX_RPM) {
            throw new IllegalArgumentException("每分钟请求数不能超过 " + MAX_RPM);
        }
        Long dailyTokens = positiveOrNull(controls.dailyTokenQuota(), "每日 Token 上限");
        Integer maxInput = positiveOrNull(controls.maxInputChars(), "最大输入字符");
        if (maxInput != null && maxInput > MAX_INPUT_CHARS) {
            throw new IllegalArgumentException("最大输入字符不能超过 " + MAX_INPUT_CHARS);
        }
        String hours = controls.allowedHours() == null || controls.allowedHours().isBlank()
                ? null : controls.allowedHours().trim();
        if (!GuardrailPolicyService.isValidHours(hours)) {
            throw new IllegalArgumentException("允许调用时段格式应为 HH:mm-HH:mm，例如 08:00-20:00");
        }
        Long callLimit = positiveOrNull(controls.chatCallLimit(), "总对话次数上限");
        Long dailyLimit = positiveOrNull(controls.chatDailyLimit(), "每日对话次数上限");
        // 每日上限比总上限还大时，每日上限永远不会先触发，多半是填反了
        if (callLimit != null && dailyLimit != null && dailyLimit > callLimit) {
            throw new IllegalArgumentException("每日对话次数上限（" + dailyLimit + "）不能大于总对话次数上限（" + callLimit + "）");
        }
        Long webLimit = positiveOrNull(controls.webSearchLimit(), "联网搜索总次数上限");
        Long webDailyLimit = positiveOrNull(controls.webSearchDailyLimit(), "联网搜索每日次数上限");
        if (webLimit != null && webDailyLimit != null && webDailyLimit > webLimit) {
            throw new IllegalArgumentException("联网搜索每日次数上限（" + webDailyLimit + "）不能大于总次数上限（" + webLimit + "）");
        }
        return new ClientControls(rpm, dailyTokens, maxInput, hours, callLimit, dailyLimit, webLimit, webDailyLimit);
    }

    static <T extends Number> T positiveOrNull(T value, String label) {
        if (value == null || value.longValue() == 0) {
            return null;
        }
        if (value.longValue() < 0) {
            throw new IllegalArgumentException(label + "不能为负数；留空表示不限");
        }
        return value;
    }

    static String summary(ClientCredential c) {
        return "rpm=" + c.getRateLimitRpm() + " dailyTokens=" + c.getDailyTokenQuota()
                + " maxInput=" + c.getMaxInputChars() + " hours=" + c.getAllowedHours()
                + " callLimit=" + c.getChatCallLimit() + " dailyCallLimit=" + c.getChatDailyLimit()
                + " webLimit=" + c.getWebSearchLimit() + " webDailyLimit=" + c.getWebSearchDailyLimit();
    }
}
