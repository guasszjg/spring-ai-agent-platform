package com.shimeta.rag.deep;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** 档位只决定预算大小 */
public enum Profile {
    AUTO, STANDARD, DEEP;

    static final int DEEP_MIN_WINDOW = 32 * 1024;

    /** @param note 写进调用链路的说明；没有要说明的为 null */
    public record Choice(Profile profile, Limits limits, String note) {
    }

    /**
     * @param capabilityProbe 模型通道的能力检测结果（JSON），没检测过为 null
     * @param stale           通道改过配置，检测结果过期
     */
    public Choice resolve(String capabilityProbe, boolean stale, Integer contextWindow) {
        if (this == DEEP) {
            return new Choice(DEEP, Limits.DEEP, null);
        }
        if (this == STANDARD) {
            return new Choice(STANDARD, Limits.STANDARD, null);
        }
        if (capabilityProbe == null || capabilityProbe.isBlank()) {
            return standard("模型通道没做过能力检测，按标准档");
        }
        if (stale) {
            return standard("能力检测结果已过期，按标准档");
        }
        if (!allPassed(capabilityProbe)) {
            return standard("能力检测有未通过项，按标准档");
        }
        if (contextWindow == null || contextWindow < DEEP_MIN_WINDOW) {
            return standard("模型上下文窗口不到 32K，按标准档");
        }
        return new Choice(DEEP, Limits.DEEP, null);
    }

    private static Choice standard(String note) {
        return new Choice(STANDARD, Limits.STANDARD, note);
    }

    private static boolean allPassed(String json) {
        try {
            JsonNode items = new ObjectMapper().readTree(json).path("items");
            if (!items.isArray() || items.isEmpty()) {
                return false;
            }
            for (JsonNode item : items) {
                if (!item.path("ok").asBoolean(false)) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
