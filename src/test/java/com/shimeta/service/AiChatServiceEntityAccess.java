package com.shimeta.service;

import com.shimeta.service.entity.EntityQuery;

/** 测试用：访问 AiChatService 的包内静态判断 */
public final class AiChatServiceEntityAccess {

    private AiChatServiceEntityAccess() {
    }

    public static boolean direct(String mode, EntityQuery.Result r, String query) {
        return AiChatService.shouldAnswerDirectly(mode, r, query);
    }
}
