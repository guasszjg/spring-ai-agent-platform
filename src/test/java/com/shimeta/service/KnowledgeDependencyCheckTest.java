package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AppUser;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.repository.AgentRepository;
import com.shimeta.repository.AgentTemplateRepository;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.ResourceGrantRepository;
import com.shimeta.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 智能体绑定别人的知识库：需要「可使用」授权；超级管理员名下的智能体不需要 */
class KnowledgeDependencyCheckTest {

    private final ResourceGrantRepository grants = mock(ResourceGrantRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final KnowledgeBaseRepository kbs = mock(KnowledgeBaseRepository.class);
    private final ResourceAuthorizationService service = new ResourceAuthorizationService(grants, users,
            mock(AgentRepository.class), kbs, mock(AgentTemplateRepository.class));

    private Agent agentOwnedBy(String ownerId, String role) {
        AppUser owner = new AppUser();
        owner.setId(ownerId);
        owner.setRole(role);
        when(users.findById(ownerId)).thenReturn(Optional.of(owner));
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb1");
        kb.setName("商场知识库");
        kb.setOwnerId("other");
        when(kbs.findById("kb1")).thenReturn(Optional.of(kb));
        Agent agent = new Agent();
        agent.setId("a1");
        agent.setOwnerId(ownerId);
        agent.setKnowledgeBaseIds(List.of("kb1"));
        return agent;
    }

    @Test
    void developerNeedsUseGrant() {
        Agent agent = agentOwnedBy("dev", "DEVELOPER");
        assertThatThrownBy(() -> service.checkAgentKnowledgeBaseDependencies(agent)).hasMessageContaining("未获得使用授权");
        when(grants.existsByResourceTypeAndResourceIdAndGranteeUserIdAndLevelIn(anyString(), eq("kb1"), eq("dev"), any()))
                .thenReturn(true);
        assertThatCode(() -> service.checkAgentKnowledgeBaseDependencies(agent)).doesNotThrowAnyException();
    }

    @Test
    void superAdminOwnerNeedsNoGrant() {
        Agent agent = agentOwnedBy("admin", "SUPER_ADMIN");
        assertThatCode(() -> service.checkAgentKnowledgeBaseDependencies(agent)).doesNotThrowAnyException();
    }
}
