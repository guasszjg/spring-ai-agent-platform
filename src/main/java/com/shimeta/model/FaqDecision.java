package com.shimeta.model;

/** 本轮 FAQ 直答的决策（v2.2 E 运营看板）：在对话服务里填写，对话结束后写成一条运营事件 */
public class FaqDecision {

    /** 智能体没打开 FAQ 直答 */
    public static final String OFF = "OFF";
    /** 打开了但本轮没有尝试：没有知识库、没有问题、或传了提示词且设置了「传入提示词时不直答」 */
    public static final String SKIPPED = "SKIPPED";
    public static final String HIT = "HIT";
    /** 正常完成匹配，没命中（无匹配、分差不足、候选冲突、数字不一致、只按审核问法直答等） */
    public static final String MISS = "MISS";
    /** 没能完整匹配：没有向量模型、向量调用失败、首次计算中、超过上限等 */
    public static final String TECHNICAL = "TECHNICAL";

    private String outcome = OFF;
    private String faqId;
    private String knowledgeBaseId;
    private String method;
    private String reason;
    private Double topScore;
    private String topQuestion;
    private Double threshold;

    public String getOutcome() {
        return outcome;
    }

    public void setOutcome(String outcome) {
        this.outcome = outcome;
    }

    public String getFaqId() {
        return faqId;
    }

    public void setFaqId(String faqId) {
        this.faqId = faqId;
    }

    public String getKnowledgeBaseId() {
        return knowledgeBaseId;
    }

    public void setKnowledgeBaseId(String knowledgeBaseId) {
        this.knowledgeBaseId = knowledgeBaseId;
    }

    public String getMethod() {
        return method;
    }

    public void setMethod(String method) {
        this.method = method;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public Double getTopScore() {
        return topScore;
    }

    public void setTopScore(Double topScore) {
        this.topScore = topScore;
    }

    public String getTopQuestion() {
        return topQuestion;
    }

    public void setTopQuestion(String topQuestion) {
        this.topQuestion = topQuestion;
    }

    public Double getThreshold() {
        return threshold;
    }

    public void setThreshold(Double threshold) {
        this.threshold = threshold;
    }
}
