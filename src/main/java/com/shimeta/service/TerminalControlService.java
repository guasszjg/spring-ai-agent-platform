package com.shimeta.service;

import com.shimeta.model.ClientCredential;
import com.shimeta.repository.ClientCredentialRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 接入终端「设备管控」的运行时检查：单次输入长度、累计对话次数。
 * 允许调用时段在鉴权过滤器里检查，限流和每日 Token 配额在流量过滤器里检查。
 * 终端设置只在护栏策略的基础上再收紧，两者同时生效
 */
@Service
public class TerminalControlService {

    private static final Logger log = LoggerFactory.getLogger(TerminalControlService.class);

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
     * 占用一次对话次数。没设上限时也计数，方便在设备管控里看到已用次数。
     * 用一条带条件的 UPDATE 原子完成，并发请求不会超过上限。
     *
     * @return false 表示次数已用完
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean reserveChatCall(ClientCredential client) {
        if (client == null || client.getId() == null) {
            return true;
        }
        return clientRepository.reserveChatCall(client.getId()) > 0;
    }

    /** 对话没拿到回答（模型失败、异常）时退还次数；失败只记日志，不影响返回给调用方的错误 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void releaseChatCall(ClientCredential client) {
        if (client == null || client.getId() == null) {
            return;
        }
        try {
            clientRepository.releaseChatCall(client.getId());
        } catch (Exception e) {
            log.warn("退还终端对话次数失败 client={}: {}", client.getId(), e.getMessage());
        }
    }

    public static String limitExceededMessage(ClientCredential client) {
        return "该接入终端的对话次数已用完（上限 " + client.getChatCallLimit() + " 次），请联系管理员在「设备管控」里调整或清零";
    }
}
