package com.shimeta.feature;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ConfigFeatureGate implements FeatureGate {

    private final boolean deepRetrieval;

    public ConfigFeatureGate(@Value("${app.features.deep-retrieval:false}") boolean deepRetrieval) {
        this.deepRetrieval = deepRetrieval;
    }

    @Override
    public boolean enabled(String feature) {
        return DEEP_RETRIEVAL.equals(feature) && deepRetrieval;
    }

    @Override
    public String reason(String feature) {
        return enabled(feature) ? null : "专业版功能";
    }
}