package com.shimeta.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shimeta.feature.FeatureGate;
import com.shimeta.model.Agent;
import com.shimeta.model.LlmProvider;
import com.shimeta.rag.deep.Limits;
import com.shimeta.rag.deep.Profile;
import com.shimeta.rag.deep.VerifiedPolicy;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 能不能用深度检索。保存、复制、AI 助手修改、发布都走这里 */
@Component
public class VerifiedModeGuard {

    static final int MIN_WINDOW = 8 * 1024;

    private final FeatureGate featureGate;
    private final LlmGatewayService gatewayService;

    public VerifiedModeGuard(FeatureGate featureGate, LlmGatewayService gatewayService) {
        this.featureGate = featureGate;
        this.gatewayService = gatewayService;
    }

    public void require(String primaryProviderId, String modelName) {
        List<String> blockers = blockers(provider(primaryProviderId, modelName));
        if (!blockers.isEmpty()) {
            throw new IllegalArgumentException("不能使用深度检索：" + String.join("；", blockers));
        }
    }

    /** 实际生效的档位和上限、收紧原因、不能用的原因 */
    public Map<String, Object> preview(Agent agent, VerifiedPolicy draft) {
        return preview(agent, draft, null, null);
    }

    /** @param draftProviderId 调试页正在试用的通道；为空时看智能体已保存的 */
    public Map<String, Object> preview(Agent agent, VerifiedPolicy draft, String draftProviderId, String draftModel) {
        VerifiedPolicy policy = (draft != null ? draft
                : agent.getVerifiedPolicy() != null ? agent.getVerifiedPolicy() : VerifiedPolicy.defaults()).normalized();
        LlmProvider p = draftProviderId == null || draftProviderId.isBlank()
                ? provider(agent.getPrimaryProviderId(), draftModel == null ? agent.getModelName() : draftModel)
                : provider(draftProviderId, draftModel);
        Profile.Choice choice = policy.profile().resolve(p == null ? null : p.getCapabilityProbe(), stale(p),
                p == null ? null : p.getContextWindow());
        Limits effective = choice.limits().cappedBy(policy.limits());
        List<String> notes = new ArrayList<>();
        if (choice.note() != null) {
            notes.add(choice.note());
        }
        if (policy.limits() != null && !effective.equals(choice.limits())) {
            notes.add("按高级设置调低了上限");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("profile", choice.profile().name());
        out.put("limits", effective);
        out.put("notes", notes);
        out.put("blockers", blockers(p));
        return out;
    }

    private List<String> blockers(LlmProvider p) {
        List<String> out = new ArrayList<>();
        if (!featureGate.enabled(FeatureGate.DEEP_RETRIEVAL)) {
            out.add("深度检索是专业版功能");
        }
        if (p == null) {
            return out;
        }
        if (p.getContextWindow() != null && p.getContextWindow() > 0 && p.getContextWindow() < MIN_WINDOW) {
            out.add("模型上下文窗口小于 8K");
        }
        // 没检测过或结果过期不拦，运行时按标准档
        if (p.getCapabilityProbe() != null && !stale(p)) {
            List<String> failed = failedItems(p.getCapabilityProbe());
            if (!failed.isEmpty()) {
                out.add("模型通道能力检测未通过：" + String.join("、", failed));
            }
        }
        return out;
    }

    private LlmProvider provider(String primaryProviderId, String modelName) {
        return gatewayService.chatProvider(primaryProviderId, modelName).orElse(null);
    }

    private static boolean stale(LlmProvider p) {
        return p != null && p.getCapabilityProbe() != null
                && !p.getCapabilityProbe().contains("\"signature\":\"" + LlmGatewayService.capabilitySignature(p) + "\"");
    }

    private static List<String> failedItems(String probe) {
        List<String> failed = new ArrayList<>();
        try {
            for (JsonNode item : new ObjectMapper().readTree(probe).path("items")) {
                if (!item.path("ok").asBoolean(false)) {
                    failed.add(item.path("label").asText());
                }
            }
        } catch (Exception e) {
            failed.add("检测结果无法读取");
        }
        return failed;
    }
}