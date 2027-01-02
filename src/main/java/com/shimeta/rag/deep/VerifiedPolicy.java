package com.shimeta.rag.deep;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 深度检索策略。
 *
 * @param limits 各项上限，只能比档位低；为空按档位。其中 0 表示这一项按档位
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record VerifiedPolicy(Integer schemaVersion, Profile profile, String missingReply, Boolean showGaps,
                             Limits limits) {

    public static final String DEFAULT_MISSING_REPLY = "这部分暂时无法确认，请咨询工作人员。";
    static final int MAX_MISSING_REPLY = 500;

    public static VerifiedPolicy defaults() {
        return new VerifiedPolicy(1, Profile.AUTO, DEFAULT_MISSING_REPLY, true, null);
    }

    /** 补上默认值；超长的回复拒绝 */
    public VerifiedPolicy normalized() {
        String reply = missingReply == null || missingReply.isBlank() ? DEFAULT_MISSING_REPLY : missingReply.strip();
        if (reply.length() > MAX_MISSING_REPLY) {
            throw new IllegalArgumentException("查不到时的回复最多 500 字");
        }
        return new VerifiedPolicy(1, profile == null ? Profile.AUTO : profile, reply,
                showGaps == null || showGaps, limits);
    }
}