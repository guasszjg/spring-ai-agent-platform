package com.shimeta.controller;

import com.shimeta.feature.FeatureGate;
import com.shimeta.model.ApiResponse;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/features")
public class FeatureController {

    private final FeatureGate featureGate;

    public FeatureController(FeatureGate featureGate) {
        this.featureGate = featureGate;
    }

    @GetMapping
    public ResponseEntity<ApiResponse<Map<String, Object>>> features() {
        Map<String, Object> deep = new LinkedHashMap<>();
        deep.put("enabled", featureGate.enabled(FeatureGate.DEEP_RETRIEVAL));
        deep.put("reason", featureGate.reason(FeatureGate.DEEP_RETRIEVAL));
        return ResponseEntity.ok(ApiResponse.ok("ok", Map.of(FeatureGate.DEEP_RETRIEVAL, deep)));
    }
}