package com.shimeta.service;

import com.shimeta.config.ToolConfigSanitizer;
import com.shimeta.model.Agent;
import com.shimeta.model.AgentStatus;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.repository.AgentDailyStatRepository;
import com.shimeta.repository.AgentRepository;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.ResourceGrantRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentServiceTest {

    @Mock
    private AgentRepository agentRepository;

    @Mock
    private AgentDailyStatRepository dailyStatRepository;

    @Mock
    private AgentConversationService conversationService;

    @Mock
    private AgentToolSecretService toolSecretService;

    @Mock
    private ResourceAuthorizationService resourceAuthService;

    @Mock
    private KnowledgeBaseRepository knowledgeBaseRepository;

    @Mock
    private ResourceGrantRepository resourceGrantRepository;

    @Mock
    private OwnerNameResolver ownerNameResolver;

    private ToolConfigSanitizer toolConfigSanitizer = new ToolConfigSanitizer();

    private AgentService agentService;

    @BeforeEach
    void setUp() {
        agentService = new AgentService(
                agentRepository,
                dailyStatRepository,
                conversationService,
                toolConfigSanitizer,
                toolSecretService,
                resourceAuthService,
                knowledgeBaseRepository,
                resourceGrantRepository,
                ownerNameResolver
        );
    }

    @Test
    void create_alwaysGeneratesCode_evenWhenCallerSendsOne() {
        when(agentRepository.save(any(Agent.class))).thenAnswer(invocation -> invocation.getArgument(0));

        for (String given : new String[]{null, "", "tech_support_v1"}) {
            Agent agent = new Agent();
            agent.setName("客服");
            agent.setCode(given);
            assertThat(agentService.create(agent, null).getCode()).matches("agent_[0-9a-f]{8}");
        }
    }

    @Test
    void apiPromptOverride_offOnCreate_untouchedByUpdate_changedOnlyByDedicatedMethod() {
        when(agentRepository.save(any(Agent.class))).thenAnswer(invocation -> invocation.getArgument(0));
        Agent created = new Agent();
        created.setName("导购");
        created.setApiPromptOverride(true);
        assertThat(agentService.create(created, null).getApiPromptOverride()).isFalse();

        Agent existing = new Agent();
        existing.setId("a1");
        existing.setName("导购");
        existing.setApiPromptOverride(false);
        when(agentRepository.findById("a1")).thenReturn(Optional.of(existing));
        when(resourceAuthService.canManageAgent(any(), eq(existing))).thenReturn(true);
        com.shimeta.security.CurrentActor admin =
                new com.shimeta.security.CurrentActor("admin-1", "admin", com.shimeta.model.UserRole.SUPER_ADMIN);

        Agent change = new Agent();
        change.setApiPromptOverride(true);
        assertThat(agentService.update("a1", change, admin).getApiPromptOverride()).isFalse();

        assertThat(agentService.updateApiPromptOverride("a1", true, admin).getApiPromptOverride()).isTrue();

        when(resourceAuthService.canManageAgent(any(), eq(existing))).thenReturn(false);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> agentService.updateApiPromptOverride("a1", false,
                        new com.shimeta.security.CurrentActor("v", "viewer", com.shimeta.model.UserRole.VIEWER)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(existing.getApiPromptOverride()).isTrue();
    }

    @Test
    void faqMissReply_normalizedAndLimited() {
        Agent existing = new Agent();
        existing.setId("a2");
        existing.setName("导购");
        when(agentRepository.findById("a2")).thenReturn(Optional.of(existing));
        when(agentRepository.save(any(Agent.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(resourceAuthService.canManageAgent(any(), eq(existing))).thenReturn(true);
        com.shimeta.security.CurrentActor admin =
                new com.shimeta.security.CurrentActor("admin-1", "admin", com.shimeta.model.UserRole.SUPER_ADMIN);

        Agent change = new Agent();
        change.setFaqDirectMissMode("fixed");
        change.setFaqDirectMissReply("  请到服务台咨询。 ");
        Agent saved = agentService.update("a2", change, admin);
        assertThat(saved.getFaqDirectMissMode()).isEqualTo("FIXED");
        assertThat(saved.getFaqDirectMissReply()).isEqualTo("请到服务台咨询。");

        Agent clear = new Agent();
        clear.setFaqDirectMissMode("whatever");
        clear.setFaqDirectMissReply("   ");
        saved = agentService.update("a2", clear, admin);
        assertThat(saved.getFaqDirectMissMode()).isEqualTo("FALLBACK");
        assertThat(saved.getFaqDirectMissReply()).isNull();
        assertThat(saved.resolveFaqMissReply()).isEqualTo(Agent.DEFAULT_FAQ_MISS_REPLY);

        Agent tooLong = new Agent();
        tooLong.setFaqDirectMissReply("字".repeat(Agent.MAX_FAQ_MISS_REPLY_CHARS + 1));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> agentService.update("a2", tooLong, admin))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void update_keepsExistingCode() {
        Agent existing = new Agent();
        existing.setId("a1");
        existing.setName("客服");
        existing.setCode("tech_support_v1");
        when(agentRepository.findById("a1")).thenReturn(java.util.Optional.of(existing));
        when(agentRepository.save(any(Agent.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(resourceAuthService.canManageAgent(any(), eq(existing))).thenReturn(true);

        Agent change = new Agent();
        change.setCode("changed");
        assertThat(agentService.update("a1", change, new com.shimeta.security.CurrentActor("admin-1", "admin", com.shimeta.model.UserRole.SUPER_ADMIN)).getCode()).isEqualTo("tech_support_v1");
    }

    @Test
    void copyAgent_clonesPromptAndTools_resetsStatsAndGeneratesNewIdentity() {
        Agent source = new Agent();
        source.setId("orig-id-123");
        source.setName("代码审计专家");
        source.setCode("code_auditor");
        source.setAvatar("💻");
        source.setCategory("代码研发");
        source.setDescription("专注代码审计与重构");
        source.setModelName("deepseek-chat");
        source.setSystemPrompt("你是一名架构级代码审计专家...");
        source.setTemperature(0.2);
        source.setTopP(0.95);
        source.setMaxTokens(4096);
        source.setTags(List.of("安全", "代码审计"));
        source.setToolsConfig("{\"bocha\":{\"enabled\":true}}");
        source.setKnowledgeBaseIds(List.of("kb-a", "kb-b"));
        source.setApiKey("sk-agent-old-secret-key");
        source.setCallCount(999L);
        source.setAvgResponseTimeMs(450.5);
        source.setStatus(AgentStatus.RUNNING);

        when(agentRepository.findById("orig-id-123")).thenReturn(Optional.of(source));
        when(resourceAuthService.canCopyAgent(any(), any())).thenReturn(true);
        when(resourceAuthService.canUseKnowledgeBase(any(), any())).thenReturn(true);
        KnowledgeBase kbA = new KnowledgeBase(); kbA.setId("kb-a");
        KnowledgeBase kbB = new KnowledgeBase(); kbB.setId("kb-b");
        when(knowledgeBaseRepository.findById("kb-a")).thenReturn(Optional.of(kbA));
        when(knowledgeBaseRepository.findById("kb-b")).thenReturn(Optional.of(kbB));

        when(agentRepository.existsByCode("code_auditor_copy")).thenReturn(false);
        when(agentRepository.save(any(Agent.class))).thenAnswer(invocation -> {
            Agent a = invocation.getArgument(0);
            a.setId("cloned-new-id");
            return a;
        });

        Agent cloned = agentService.copyAgent("orig-id-123");

        assertThat(cloned).isNotNull();
        assertThat(cloned.getName()).isEqualTo("代码审计专家 (副本)");
        assertThat(cloned.getCode()).isEqualTo("code_auditor_copy");
        assertThat(cloned.getSystemPrompt()).isEqualTo("你是一名架构级代码审计专家...");
        assertThat(cloned.getToolsConfig()).isEqualTo("{\"bocha\":{\"enabled\":true}}");
        assertThat(cloned.getKnowledgeBaseIds()).containsExactly("kb-a", "kb-b");
        assertThat(cloned.getTemperature()).isEqualTo(0.2);
        assertThat(cloned.getAvatar()).isEqualTo("💻");
        assertThat(cloned.getCategory()).isEqualTo("代码研发");
        assertThat(cloned.getTags()).containsExactly("安全", "代码审计");
        assertThat(cloned.getCallCount()).isEqualTo(0L);
        assertThat(cloned.getAvgResponseTimeMs()).isEqualTo(0.0);
        assertThat(cloned.getApiKey()).isNull();
    }

    @Test
    void developerCannotUpdateOrDeleteSystemAgent() {
        Agent systemAgent = new Agent();
        systemAgent.setId("sys-1");
        systemAgent.setIsSystem(true);
        systemAgent.setOwnerUsername("system");
        when(agentRepository.findById("sys-1")).thenReturn(Optional.of(systemAgent));

        com.shimeta.security.CurrentActor devActor =
                new com.shimeta.security.CurrentActor("user-dev", "guass", com.shimeta.model.UserRole.DEVELOPER);
        when(resourceAuthService.canManageAgent(eq(devActor), eq(systemAgent))).thenReturn(false);

        // Attempt update
        Agent patch = new Agent();
        patch.setName("Modified Name");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> {
            agentService.update("sys-1", patch, devActor);
        });

        // Attempt delete
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> {
            agentService.delete("sys-1", devActor);
        });
    }

    @Test
    void copyAgentByDeveloper_assignsDeveloperOwnership() {
        Agent systemAgent = new Agent();
        systemAgent.setId("sys-orig");
        systemAgent.setName("SQL优化专家");
        systemAgent.setCode("sql_expert");
        systemAgent.setIsSystem(true);

        when(agentRepository.findById("sys-orig")).thenReturn(Optional.of(systemAgent));
        when(agentRepository.existsByCode("sql_expert_copy")).thenReturn(false);
        when(agentRepository.save(any(Agent.class))).thenAnswer(invocation -> invocation.getArgument(0));

        com.shimeta.security.CurrentActor devActor =
                new com.shimeta.security.CurrentActor("user-dev", "guass", com.shimeta.model.UserRole.DEVELOPER);
        when(resourceAuthService.canCopyAgent(eq(devActor), eq(systemAgent))).thenReturn(true);

        Agent copy = agentService.copyAgent("sys-orig", devActor);

        assertThat(copy.getIsSystem()).isFalse();
        assertThat(copy.getOwnerId()).isEqualTo("user-dev");
        assertThat(copy.getOwnerUsername()).isEqualTo("guass");
    }

    @Test
    void dashboardStats_developerOnlyIncludesOwnedAgents() {
        Agent mine = new Agent();
        mine.setId("mine-1");
        mine.setName("我的客服");
        mine.setOwnerId("user-dev");
        mine.setCallCount(10L);
        mine.setStatus(AgentStatus.RUNNING);

        Agent system = new Agent();
        system.setId("sys-1");
        system.setName("平台公共助手");
        system.setIsSystem(true);
        system.setOwnerId("admin");
        system.setCallCount(999L);
        system.setStatus(AgentStatus.RUNNING);

        when(agentRepository.findAll()).thenReturn(List.of(mine, system));
        when(dailyStatRepository.findByStatDateBetween(any(), any())).thenReturn(List.of());
        when(conversationService.tokenUsageByModel(any(), any(), any(), any())).thenReturn(Map.of());
        when(conversationService.latestModelByAgent(any())).thenReturn(Map.of());

        com.shimeta.security.CurrentActor devActor =
                new com.shimeta.security.CurrentActor("user-dev", "guass", com.shimeta.model.UserRole.DEVELOPER);
        com.shimeta.model.DashboardStats asDev = agentService.getDashboardStats("7days", devActor);
        assertThat(asDev.getTotalAgents()).isEqualTo(1);
        assertThat(asDev.getTotalCalls()).isEqualTo(10L);

        com.shimeta.security.CurrentActor adminActor =
                new com.shimeta.security.CurrentActor("admin-1", "admin", com.shimeta.model.UserRole.SUPER_ADMIN);
        com.shimeta.model.DashboardStats asAdmin = agentService.getDashboardStats("7days", adminActor);
        assertThat(asAdmin.getTotalAgents()).isEqualTo(2);
        assertThat(asAdmin.getTotalCalls()).isEqualTo(1009L);
    }

    private static com.shimeta.model.AgentDailyStat dailyStat(String agentId, long calls, long tokens, long failovers) {
        com.shimeta.model.AgentDailyStat row = new com.shimeta.model.AgentDailyStat();
        row.setAgentId(agentId);
        row.setStatDate(java.time.LocalDate.now());
        row.setCallCount(calls);
        row.setSuccessCount(calls);
        row.setPromptTokens(tokens);
        row.setFailoverCount(failovers);
        return row;
    }

    @Test
    void dashboardStats_countsDeletedAgentsForSuperAdminOnly_andRanksByPeriodCalls() {
        Agent mine = new Agent();
        mine.setId("mine-1");
        mine.setName("累计多但本期少");
        mine.setOwnerId("user-dev");
        mine.setCallCount(999L);
        mine.setStatus(AgentStatus.RUNNING);

        Agent other = new Agent();
        other.setId("other-1");
        other.setName("本期多");
        other.setOwnerId("user-other");
        other.setCallCount(5L);
        other.setStatus(AgentStatus.RUNNING);

        Agent idle = new Agent();
        idle.setId("idle-1");
        idle.setName("本期没调用");
        idle.setOwnerId("user-other");
        idle.setCallCount(500L);
        idle.setStatus(AgentStatus.RUNNING);

        when(agentRepository.findAll()).thenReturn(List.of(mine, other, idle));
        when(dailyStatRepository.findByStatDateBetween(any(), any())).thenAnswer(inv ->
                inv.getArgument(1, java.time.LocalDate.class).equals(java.time.LocalDate.now())
                        ? List.of(dailyStat("mine-1", 1, 100, 0), dailyStat("other-1", 5, 200, 2), dailyStat("deleted-1", 3, 700, 1))
                        : List.of());
        when(conversationService.tokenUsageByModel(any(), any(), any(), any())).thenReturn(Map.of());
        when(conversationService.latestModelByAgent(any())).thenReturn(Map.of());

        com.shimeta.model.DashboardStats asAdmin = agentService.getDashboardStats("today",
                new com.shimeta.security.CurrentActor("admin-1", "admin", com.shimeta.model.UserRole.SUPER_ADMIN));
        assertThat(asAdmin.getPromptTokens()).isEqualTo(1000L);
        assertThat(asAdmin.getDeletedAgentTokens()).isEqualTo(700L);
        assertThat(asAdmin.getPeriodCalls()).isEqualTo(9L);
        assertThat(asAdmin.getFailoverCount()).isEqualTo(3L);
        assertThat(asAdmin.getRanking()).extracting(com.shimeta.model.DashboardStats.RankingItem::getName)
                .containsExactly("本期多", "累计多但本期少");
        assertThat(asAdmin.getRanking().get(0).getCalls()).isEqualTo(5L);
        org.mockito.Mockito.verify(conversationService).tokenUsageByModel(any(), org.mockito.ArgumentMatchers.isNull(), any(), any());

        com.shimeta.model.DashboardStats asDev = agentService.getDashboardStats("today",
                new com.shimeta.security.CurrentActor("user-dev", "guass", com.shimeta.model.UserRole.DEVELOPER));
        assertThat(asDev.getPromptTokens()).isEqualTo(100L);
        assertThat(asDev.getDeletedAgentTokens()).isZero();
        assertThat(asDev.getFailoverCount()).isZero();
    }

    @Test
    void updateRecordsPromptVersionWithClientSourceFilteredAndNote() {
        AgentPromptVersionService versions = org.mockito.Mockito.mock(AgentPromptVersionService.class);
        agentService.setPromptVersionService(versions);
        com.shimeta.security.CurrentActor dev =
                new com.shimeta.security.CurrentActor("u-dev", "dev", com.shimeta.model.UserRole.DEVELOPER);
        Agent existing = new Agent();
        existing.setId("a-1");
        existing.setOwnerId("u-dev");
        existing.setSystemPrompt("旧提示词");
        when(agentRepository.findById("a-1")).thenReturn(Optional.of(existing));
        when(resourceAuthService.canManageAgent(dev, existing)).thenReturn(true);
        when(agentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        Agent patch = new Agent();
        patch.setSystemPrompt("新提示词");
        patch.setPromptChangeNote("补充退货规则");
        patch.setPromptChangeSource("ASSISTANT"); // 前端不能冒充服务端来源
        agentService.update("a-1", patch, dev);

        verify(versions).recordChange("a-1", "旧提示词", "新提示词", AgentPromptVersionService.SOURCE_EDIT, "补充退货规则", dev);
    }

    private Agent verifiedAgent() {
        Agent existing = new Agent();
        existing.setId("v1");
        existing.setName("旧名");
        existing.setKnowledgeMode("VERIFIED");
        existing.setVerifiedPolicy(com.shimeta.rag.deep.VerifiedPolicy.defaults());
        existing.setVerifiedPolicyRevision(2L);
        when(agentRepository.findById("v1")).thenReturn(java.util.Optional.of(existing));
        when(resourceAuthService.canManageAgent(any(), any())).thenReturn(true);
        return existing;
    }

    @Test
    void verifiedAgentCanStillBeSavedWhenFeatureIsOff() {
        Agent existing = verifiedAgent();
        when(agentRepository.save(any(Agent.class))).thenAnswer(i -> i.getArgument(0));
        Agent update = new Agent();
        update.setName("新名");
        update.setKnowledgeMode("VERIFIED");

        agentService.update("v1", update, null);

        org.junit.jupiter.api.Assertions.assertEquals("新名", existing.getName());
        org.junit.jupiter.api.Assertions.assertEquals(2L, existing.getVerifiedPolicyRevision());
    }

    @Test
    void stalePolicyRevisionConflictsAndNewVerifiedIsRefusedWithoutFeature() {
        Agent existing = verifiedAgent();
        Agent stale = new Agent();
        stale.setVerifiedPolicy(new com.shimeta.rag.deep.VerifiedPolicy(1, null, "别的回复", false, null));
        stale.setVerifiedPolicyRevision(1L);
        org.junit.jupiter.api.Assertions.assertThrows(VerifiedPolicyConflictException.class, () -> agentService.update("v1", stale, null));

        existing.setKnowledgeMode("PRE_RETRIEVE");
        Agent choose = new Agent();
        choose.setName("新名");
        choose.setKnowledgeMode("VERIFIED");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> agentService.update("v1", choose, null));
        org.junit.jupiter.api.Assertions.assertEquals("旧名", existing.getName());
    }
}
