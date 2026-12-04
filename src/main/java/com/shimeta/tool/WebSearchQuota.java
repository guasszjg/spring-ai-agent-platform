package com.shimeta.tool;

/**
 * 单次对话的联网搜索次数控制（目前用于接入终端的设备管控）。
 * 每次真正执行联网搜索工具前占用一次；搜索失败或走模拟通道（没有产生费用）时退还。
 * 没有设置时（控制台调试、分享链接、未带终端的开放调用）不限制也不计数
 */
public interface WebSearchQuota {

    /** 联网搜索前调用。allowed 为 false 时不执行搜索，把 deniedMessage 作为工具结果交给模型 */
    Grant acquire();

    /** 一次占用的结果；refund 在搜索没有产生费用时调用 */
    record Grant(boolean allowed, String deniedMessage, Runnable refund) {
        public static Grant allow(Runnable refund) {
            return new Grant(true, null, refund);
        }

        public static Grant deny(String message) {
            return new Grant(false, message, () -> { });
        }
    }
}
