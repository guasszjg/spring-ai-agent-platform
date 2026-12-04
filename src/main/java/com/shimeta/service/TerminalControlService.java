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

    /** 占用一次联网搜索次数，规则与对话次数相同：总次数和当天次数同时检查、同时加 1 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CallReservation reserveWebSearch(ClientCredential client) {
        if (client == null || client.getId() == null) {
            return CallReservation.none();
        }
        LocalDate today = LocalDate.now();
        if (clientRepository.reserveWebSearch(client.getId(), today) > 0) {
            return new CallReservation(true, null, today, client);
        }
        ClientCredential fresh = clientRepository.findById(client.getId()).orElse(client);
        boolean totalUsedUp = fresh.getWebSearchLimit() != null && fresh.getWebSearchUsed() >= fresh.getWebSearchLimit();
        return new CallReservation(false, totalUsedUp ? LimitHit.TOTAL : LimitHit.DAILY, today, fresh);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void releaseWebSearch(CallReservation reservation) {
        if (reservation == null || !reservation.allowed() || reservation.client() == null || reservation.day() == null) {
            return;
        }
        try {
            clientRepository.releaseWebSearch(reservation.client().getId(), reservation.day());
        } catch (Exception e) {
            log.warn("退还终端联网搜索次数失败 client={}: {}", reservation.client().getId(), e.getMessage());
        }
    }

    /** 交给模型的工具结果：不搜索，让模型照常回答并告诉用户拿不到最新信息 */
    public static String webSearchDeniedMessage(CallReservation r) {
        ClientCredential c = r.client();
        String reason = r.hit() == LimitHit.DAILY
                ? "该设备今日联网搜索次数已用完（每日上限 " + c.getWebSearchDailyLimit() + " 次，明天 00:00 恢复）"
                : "该设备联网搜索总次数已用完（总上限 " + c.getWebSearchLimit() + " 次）";
        return "【联网搜索次数已用完】" + reason + "，本次没有联网。请不要再调用联网搜索工具，"
                + "直接根据知识库和已有知识回答，并告诉用户暂时无法获取最新的网络信息。";
    }

    /**
     * 为一次开放对话创建联网搜索次数控制。终端为空时返回 null（不限制、不计数）。
     * 按对话计次：一次对话里只要有一次搜索成功就扣 1 次，同一次对话里再搜索不再扣；
     * 这次对话的搜索全部失败时退还。第一次被拒后不再查库，后面的搜索直接拒绝
     */
    public TerminalWebSearchQuota webSearchQuota(ClientCredential client) {
        return client == null || client.getId() == null ? null : new TerminalWebSearchQuota(this, client);
    }

    public static final class TerminalWebSearchQuota implements com.shimeta.tool.WebSearchQuota {
        private final TerminalControlService service;
        private final ClientCredential client;
        private String deniedMessage;
        private LimitHit deniedBy;
        /** 本次对话已经扣掉的那 1 次；为空表示还没扣 */
        private CallReservation reserved;
        /** 本次对话已放行、还没退还的搜索数（工具按顺序执行，退还时之前的搜索都已结束，没退还的就是成功的） */
        private int outstanding;

        TerminalWebSearchQuota(TerminalControlService service, ClientCredential client) {
            this.service = service;
            this.client = client;
        }

        @Override
        public synchronized Grant acquire() {
            if (deniedMessage != null) {
                return Grant.deny(deniedMessage);
            }
            if (reserved == null) {
                CallReservation r = service.reserveWebSearch(client);
                if (!r.allowed()) {
                    deniedBy = r.hit();
                    deniedMessage = webSearchDeniedMessage(r);
                    return Grant.deny(deniedMessage);
                }
                reserved = r;
            }
            outstanding++;
            return Grant.allow(this::searchFailed);
        }

        /** 一次搜索没有产生费用：如果这次对话还没有成功的搜索，就把扣掉的 1 次退回去 */
        private synchronized void searchFailed() {
            outstanding = Math.max(0, outstanding - 1);
            if (outstanding == 0 && reserved != null) {
                service.releaseWebSearch(reserved);
                reserved = null;
            }
        }

        /** 本次对话是否扣了联网次数 */
        public synchronized boolean charged() {
            return reserved != null;
        }

        /** 本次对话里联网搜索是否因次数用完被拦过；为空表示没有 */
        public synchronized String limitedBy() {
            if (deniedBy == null) {
                return null;
            }
            return deniedBy == LimitHit.DAILY ? "daily" : "total";
        }
    }

    /** 距离明天 00:00 的秒数，用作每日次数用完时的 Retry-After */
    public static long secondsUntilTomorrow(LocalDateTime now) {
        return Math.max(1, Duration.between(now, now.toLocalDate().plusDays(1).atStartOfDay()).getSeconds());
    }
}
