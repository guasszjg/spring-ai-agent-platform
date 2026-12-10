package com.shimeta.model;

/**
 * 一次对话实际使用的「FAQ 优先直答」设置。
 * <p>
 * 线上（开放接口、分享链接）用智能体已发布的设置；调试页带了本窗口的草稿时用草稿，
 * 这样在调试页改了开关、门槛或没命中时的处理方式，不发布就只影响调试，不影响线上。
 * 草稿只由控制台调试接口接收，开放接口自己构造请求，不会带它。
 */
public class FaqDirectSettings {

    private Boolean faqDirectAnswer;
    private Double faqDirectThreshold;
    private Boolean faqDirectSkipOnPrompt;
    private String faqDirectMissMode;
    private String faqDirectMissReply;

    public Boolean getFaqDirectAnswer() {
        return faqDirectAnswer;
    }

    public void setFaqDirectAnswer(Boolean faqDirectAnswer) {
        this.faqDirectAnswer = faqDirectAnswer;
    }

    public Double getFaqDirectThreshold() {
        return faqDirectThreshold;
    }

    public void setFaqDirectThreshold(Double faqDirectThreshold) {
        this.faqDirectThreshold = faqDirectThreshold;
    }

    public Boolean getFaqDirectSkipOnPrompt() {
        return faqDirectSkipOnPrompt;
    }

    public void setFaqDirectSkipOnPrompt(Boolean faqDirectSkipOnPrompt) {
        this.faqDirectSkipOnPrompt = faqDirectSkipOnPrompt;
    }

    public String getFaqDirectMissMode() {
        return faqDirectMissMode;
    }

    public void setFaqDirectMissMode(String faqDirectMissMode) {
        this.faqDirectMissMode = faqDirectMissMode;
    }

    public String getFaqDirectMissReply() {
        return faqDirectMissReply;
    }

    public void setFaqDirectMissReply(String faqDirectMissReply) {
        this.faqDirectMissReply = faqDirectMissReply;
    }

    /** 本轮生效的设置：有草稿用草稿（草稿里没给的项沿用已发布的），否则用智能体已发布的 */
    public static Effective resolve(Agent agent, FaqDirectSettings draft) {
        boolean enabled = draft != null && draft.faqDirectAnswer != null
                ? draft.faqDirectAnswer : agent.isFaqDirectAnswerEnabled();
        double threshold = draft != null && draft.faqDirectThreshold != null
                ? Agent.clampFaqDirectThreshold(draft.faqDirectThreshold) : agent.resolveFaqDirectThreshold();
        boolean skip = draft != null && draft.faqDirectSkipOnPrompt != null
                ? draft.faqDirectSkipOnPrompt : Boolean.TRUE.equals(agent.getFaqDirectSkipOnPrompt());
        String mode = Agent.normalizeFaqMissMode(draft != null && draft.faqDirectMissMode != null
                ? draft.faqDirectMissMode : agent.getFaqDirectMissMode());
        String reply;
        if (draft != null && draft.faqDirectMissReply != null) {
            String s = draft.faqDirectMissReply.strip();
            if (s.length() > Agent.MAX_FAQ_MISS_REPLY_CHARS) {
                s = s.substring(0, Agent.MAX_FAQ_MISS_REPLY_CHARS);
            }
            reply = s.isEmpty() ? Agent.DEFAULT_FAQ_MISS_REPLY : s;
        } else {
            reply = agent.resolveFaqMissReply();
        }
        return new Effective(enabled, threshold, skip, Agent.FAQ_MISS_FIXED.equals(mode), reply, draft != null);
    }

    /** 解析后的设置；fromDraft 表示用的是调试页草稿 */
    public record Effective(boolean enabled, double threshold, boolean skipOnPrompt, boolean missFixed,
                            String missReply, boolean fromDraft) {
    }
}
