package com.shimeta.service;

import com.shimeta.feature.ConfigFeatureGate;
import com.shimeta.model.Agent;
import com.shimeta.model.LlmProvider;
import com.shimeta.rag.deep.Limits;
import com.shimeta.rag.deep.Profile;
import com.shimeta.rag.deep.VerifiedPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VerifiedModeGuardTest {

    private static VerifiedModeGuard guard(boolean on, LlmProvider provider) {
        LlmGatewayService gateway = mock(LlmGatewayService.class);
        when(gateway.chatProvider(any(), any())).thenReturn(Optional.ofNullable(provider));
        return new VerifiedModeGuard(new ConfigFeatureGate(on), gateway);
    }

    private static LlmProvider provider(Integer window, Boolean passed) {
        LlmProvider p = new LlmProvider();
        p.setContextWindow(window);
        if (passed != null) {
            p.setCapabilityProbe("{\"signature\":\"" + LlmGatewayService.capabilitySignature(p)
                    + "\",\"items\":[{\"label\":\"工具调用\",\"ok\":" + passed + "}]}");
        }
        return p;
    }

    private static String refusal(VerifiedModeGuard guard) {
        return assertThrows(IllegalArgumentException.class, () -> guard.require(null, "m")).getMessage();
    }

    @Test
    void refusedWhenFeatureOffSmallWindowOrFailedProbe() {
        assertTrue(refusal(guard(false, provider(65536, true))).contains("专业版"));
        assertTrue(refusal(guard(true, provider(4096, true))).contains("8K"));
        assertTrue(refusal(guard(true, provider(65536, false))).contains("工具调用"));
    }

    @Test
    void allowedWhenPassedOrNeverProbed() {
        assertDoesNotThrow(() -> guard(true, provider(65536, true)).require(null, "m"));
        assertDoesNotThrow(() -> guard(true, provider(null, null)).require(null, "m"));
    }

    @Test
    void previewShowsEffectiveLimits() {
        VerifiedPolicy draft = new VerifiedPolicy(1, Profile.DEEP, null, null, new Limits(2, 0, 0, 0, 0, 0));
        var out = guard(true, provider(65536, true)).preview(new Agent(), draft);

        assertEquals("DEEP", out.get("profile"));
        assertEquals(2, ((Limits) out.get("limits")).retrievals());
        assertEquals(20, ((Limits) out.get("limits")).pages());
        assertEquals(List.of(), out.get("blockers"));
    }

    @Test
    void policyDefaultsAndReplyLength() {
        VerifiedPolicy p = new VerifiedPolicy(null, null, "  ", null, null).normalized();
        assertEquals(VerifiedPolicy.defaults(), p);
        assertThrows(IllegalArgumentException.class,
                () -> new VerifiedPolicy(1, null, "字".repeat(501), null, null).normalized());
    }

    @Test
    void knowledgeModeAcceptsVerified() {
        assertEquals("VERIFIED", Agent.normalizeKnowledgeMode("verified"));
    }
}