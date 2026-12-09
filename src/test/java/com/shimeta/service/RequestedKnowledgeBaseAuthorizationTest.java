package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.UserRole;
import com.shimeta.repository.AgentRepository;
import com.shimeta.repository.AgentTemplateRepository;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.ResourceGrantRepository;
import com.shimeta.repository.UserRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 开放接口按次指定知识库时的权限校验：存在、启用、有使用权限、来源一致 */
class RequestedKnowledgeBaseAuthorizationTest {

    private final ResourceGrantRepository grants = mock(ResourceGrantRepository.class);
    private final KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
    private final ResourceAuthorizationService service = new ResourceAuthorizationService(
            grants, mock(UserRepository.class), mock(AgentRepository.class), kbRepo, mock(AgentTemplateRepository.class));
    private final CurrentActor dev = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
    private Map<String, KnowledgeBase> kbs;

    private static KnowledgeBase kb(String id, String owner, String provider, boolean enabled) {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(id);
        kb.setName(id);
        kb.setOwnerId(owner);
        kb.setProvider(provider);
        kb.setEnabled(enabled);
        return kb;
    }

    @BeforeEach
    void setUp() {
        kbs = Map.of(
                "kb-mine", kb("kb-mine", "u1", "SPRING_AI", true),
                "kb-mine-2", kb("kb-mine-2", "u1", "SPRING_AI", true),
                "kb-off", kb("kb-off", "u1", "SPRING_AI", false),
                "kb-other", kb("kb-other", "u2", "SPRING_AI", true),
                "kb-shared", kb("kb-shared", "u2", "SPRING_AI", true),
                "kb-viewonly", kb("kb-viewonly", "u2", "SPRING_AI", true),
                "kb-dify", kb("kb-dify", "u1", "DIFY", true));
        when(kbRepo.findAllById(any())).thenAnswer(inv -> {
            Iterable<String> ids = inv.getArgument(0);
            List<KnowledgeBase> found = new java.util.ArrayList<>();
            ids.forEach(id -> { if (kbs.containsKey(id)) found.add(kbs.get(id)); });
            return found;
        });
        // kb-shared 有 USE 授权；kb-viewonly 只有查看授权（查询 USE 级别时返回 false）
        when(grants.existsByResourceTypeAndResourceIdAndGranteeUserIdAndLevelIn(any(), eq("kb-shared"), eq("u1"), anyCollection()))
                .thenReturn(true);
        when(grants.existsByResourceTypeAndResourceIdAndGranteeUserIdAndLevelIn(any(), eq("kb-viewonly"), eq("u1"), eq(Set.of("USE"))))
                .thenReturn(false);
    }

    @Test
    void allowsOwnAndUseGrantedKnowledgeBases() {
        assertThatCode(() -> service.checkRequestedKnowledgeBases(dev, List.of("kb-mine", "kb-mine-2", "kb-shared")))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsMissingDisabledAndUnauthorizedKnowledgeBases() {
        assertThatThrownBy(() -> service.checkRequestedKnowledgeBases(dev, List.of("kb-mine", "kb-not-exist")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.checkRequestedKnowledgeBases(dev, List.of("kb-off")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.checkRequestedKnowledgeBases(dev, List.of("kb-other")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> service.checkRequestedKnowledgeBases(dev, List.of("kb-viewonly")))
                .as("只有查看权限不能用于对话检索")
                .isInstanceOf(IllegalStateException.class);
        CurrentActor viewer = new CurrentActor("u1", "viewer", UserRole.VIEWER);
        assertThatThrownBy(() -> service.checkRequestedKnowledgeBases(viewer, List.of("kb-mine")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsMixingSpringAiAndDifySources() {
        assertThatThrownBy(() -> service.checkRequestedKnowledgeBases(dev, List.of("kb-mine", "kb-dify")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("一种知识来源");
    }
}
