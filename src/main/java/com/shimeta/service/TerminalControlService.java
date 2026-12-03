package com.shimeta.service;

import com.shimeta.model.ClientCredential;
import com.shimeta.repository.ClientCredentialRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 接入终端「设备管控」的运行时检查：单次输入长度、对话次数（总次数 + 每日次数）。
 * 允许调用时段在鉴权过滤器里检查，限流和每日 Token 配额在流量过滤器里检查。
 * 终端设置只在护栏策略的基础上再收紧，两者同时生效
 */
@Service
public class TerminalControlService {

    private static final Logger log = LoggerFactory.getLogger(TerminalControlService.class);

    /** 次数被拒的原因：总次数用完需要管理员处理；每日次数用完到第二天 00:00 自动恢复 */
    public enum LimitHit { TOTAL, DAILY }

    /**
     * 一次占用的结果。allowed 为 false 时 hit 说明是哪个上限；day 是计入的日期，退还时只退这一天的次数。
     * 终端为空（未带终端或终端管控关闭）时视为放行且不计数
     */
    public record CallReservation(boolean allowed, LimitHit hit, LocalDate day, ClientCredential client) {
        static CallReservation none() {
            return new CallReservation(true, null, null, null);
        }
    }

    private final ClientCredentialRepository clientRepository;

    public TerminalControlService(ClientCredentialRepository clientRepository) {
        this.clientRepository = clientRepository;
    }

    /** 输入超过终端的单次字符上限时返回提示，否则返回 null */
    public String checkInput(ClientCredential client, String message) {
        if (client == null || client.getMaxInputChars() == null || client.getMaxInputChars() <= 0 || message == null) {
            return null;
        }
        int limit = client.getMaxInputChars();
        return message.length() > limit
                ? "输入字符数 " + message.length() + " 超过该接入终端的最大限制 " + limit
                : null;
    }

    /**
     * 占用一次对话次数，总次数和当天次数同时加 1。没设上限时也计数，方便在设备管控里看到已用次数。
     * 用一条带条件的 UPDATE 原子完成，并发请求不会超过任何一个上限
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CallReservation reserveChatCall(ClientCredential client) {
        if (client == null || client.getId() == null) {
            return CallReservation.none();
        }
        LocalDate today = LocalDate.now();
        if (clientRepository.reserveChatCall(client.getId(), today) > 0) {
            return new CallReservation(true, null, today, client);
        }
        // 被拒后重新读一次计数，判断是哪个上限；两个都用完时报总次数，因为它需要管理员处理
        ClientCredential fresh = clientRepository.findById(client.getId()).orElse(client);
        boolean totalUsedUp = fresh.getChatCallLimit() != null && fresh.getChatCallsUsed() >= fresh.getChatCallLimit();
        return new CallReservation(false, totalUsedUp ? LimitHit.TOTAL : LimitHit.DAILY, today, fresh);
    }

    /** 对话没拿到回答（模型失败、异常）时退还次数；失败只记日志，不影响返回给调用方的错误 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void releaseChatCall(CallReservation reservation) {
        if (reservation == null || !reservation.allowed() || reservation.client() == null || reservation.day() == null) {
            return;
        }
        try {
            clientRepository.releaseChatCall(reservation.client().getId(), reservation.day());
        } catch (Exception e) {
            log.warn("退还终端对话次数失败 client={}: {}", reservation.client().getId(), e.getMessage());
        }
    }

    public static String limitExceededMessage(CallReservation r) {
        ClientCredential c = r.client();
        if (r.hit() == LimitHit.DAILY) {
            return "该接入终端今日对话次数已用完（每日上限 " + c.getChatDailyLimit() + " 次），明天 00:00 自动恢复";
        }
        return "该接入终端的对话总次数已用完（总上限 " + c.getChatCallLimit() + " 次），请联系管理员在「设备管控」里调整或清零";
    }

    /** 距离明天 00:00 的秒数，用作每日次数用完时的 Retry-After */
    public static long secondsUntilTomorrow(LocalDateTime now) {
        return Math.max(1, Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay()).getSeconds());
    }
}
