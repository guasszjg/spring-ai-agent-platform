package com.shimeta.feature;

/** 专业版功能开关。授权模块以后实现同一接口替换，调用方不改 */
public interface FeatureGate {

    String DEEP_RETRIEVAL = "deep_retrieval";

    boolean enabled(String feature);

    /** 没开时给界面看的原因；开着返回 null */
    String reason(String feature);
}