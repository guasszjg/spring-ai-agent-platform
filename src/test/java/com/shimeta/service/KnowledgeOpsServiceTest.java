package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversationMessage;
import com.shimeta.model.ChatRequest;
import com.shimeta.model.ChatResponse;
import com.shimeta.model.FaqDecision;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.UserRole;
import com.shimeta.repository.AgentConversationMessageRepository;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeCorrectionRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** v2.2 E：运营事件的写入字段、比例口径、按知识库的归属和权限 */
class KnowledgeOpsServiceTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AgentConversationMessageRepository msgRepo = mock(AgentConversationMessageRepository.class);
    private final AgentService agentService = mock(AgentService.class);
    private final KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
    private final KnowledgeCorrectionRepository corrRepo = mock(KnowledgeCorrectionRepository.class);
    private final ResourceAuthorizationService auth = mock(ResourceAuthorizationService.class);
    private final CurrentActor dev = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
    private KnowledgeOpsService service;

    @BeforeEach
    void setUp() {
        service = new KnowledgeOpsService(jdbc, msgRepo, agentService, kbRepo, corrRepo, auth);
    }

    private static AgentConversationMessage msg(String id, String role) {
        AgentConversationMessage m = new AgentConversationMessage();
        m.setId(id);
        m.setRole(role);
        return m;
    }

    @Test
    @DisplayName("写事件：命中的 FAQ、所在库、回复途径、渠道、知识库键和消息 ID")
    void recordWritesDecision() {
        ChatRequest req = new ChatRequest();
        req.setAgentId("a1");
        req.setChannel("api");
        req.setEffectiveKnowledgeBaseIds(List.of("kb1", "kb2"));
        FaqDecision d = new FaqDecision();
        d.setOutcome(FaqDecision.HIT);
        d.setFaqId("f1");
        d.setKnowledgeBaseId("kb2");
        d.setMethod("exact");
        d.setTopScore(1.0);
        d.setThreshold(0.92);
        req.setFaqDecision(d);
        ChatResponse resp = new ChatResponse("a1", "广告机", "答案", 30L, "faq-direct", 0);
        resp.setSource("FAQ");
        resp.setConversationId("conv1");
        resp.setDegraded(false);
        when(msgRepo.findByConversationIdOrderByCreatedAtDesc(eq("conv1"), any()))
                .thenReturn(List.of(msg("m2", "assistant"), msg("m1", "user")));

        service.record(req, resp, null, System.currentTimeMillis() - 40, 0);

        ArgumentCaptor<Object[]> cap = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).update(anyString(), cap.capture());
        Object[] a = cap.getValue();
        assertThat(a[1]).isEqualTo("a1");
        assertThat(a[2]).isEqualTo("api");
        assertThat(a[3]).isEqualTo("conv1");
        assertThat(a[4]).isEqualTo("m2");
        assertThat(a[5]).isEqualTo("m1");
        assertThat(a[6]).isEqualTo(",kb1,kb2,");
        assertThat(a[7]).isEqualTo("HIT");
        assertThat(a[9]).isEqualTo("kb2");
        assertThat(a[15]).isEqualTo("FAQ");
        assertThat(a[16]).isEqualTo(true);
    }

    @Test
    @DisplayName("出错的轮次记为 ERROR；没有决策时按直答关闭；写失败不抛出")
    void recordErrorAndFailure() {
        ChatRequest req = new ChatRequest();
        req.setAgentId("a1");
        when(jdbc.update(anyString(), any(Object[].class))).thenThrow(new RuntimeException("db down"));
        service.record(req, null, new IllegalStateException("模型超时"), System.currentTimeMillis(), 0);
        assertThat(KnowledgeOpsService.replyPath(null, new RuntimeException())).isEqualTo("ERROR");
        assertThat(KnowledgeOpsService.channel(null)).isEqualTo("debug");
        assertThat(KnowledgeOpsService.kbKey(List.of())).isNull();
    }

    @Test
    @DisplayName("比例：直答率按尝试算，业务未命中率去掉技术异常，分母为 0 时没有数据")
    void rates() {
        Map<String, Object> row = new HashMap<>();
        row.put("total", 12L);
        row.put("attempted", 10L);
        row.put("hits", 6L);
        row.put("misses", 2L);
        row.put("technical", 2L);
        row.put("fallback", 3L);
        Map<String, Object> v = KnowledgeOpsService.rates(row);
        assertThat(v.get("directRate")).isEqualTo(0.6);
        assertThat(v.get("missRate")).isEqualTo(0.25);
        assertThat(v.get("fallbackRate")).isEqualTo(0.3);
        assertThat(KnowledgeOpsService.rates(new HashMap<>()).get("directRate")).isNull();
    }

    @Test
    @DisplayName("看板 SQL：WHERE 和条件之间有空格（文本块会去掉行尾空格）")
    void dashboardSqlIsWellFormed() {
        Agent a1 = new Agent();
        a1.setId("a1");
        when(agentService.getById("a1")).thenReturn(Optional.of(a1));
        when(auth.canViewAgent(any(), any())).thenReturn(true);
        when(jdbc.queryForMap(anyString(), any(Object[].class))).thenReturn(new HashMap<>());
        service.dashboard(new KnowledgeOpsService.Query("a1", null, null, 7, null), dev);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).queryForMap(sql.capture(), any(Object[].class));
        verify(jdbc).queryForList(sql.capture(), any(Object[].class));
        verify(jdbc, org.mockito.Mockito.times(4)).queryForObject(sql.capture(), eq(Long.class), any(Object[].class));
        assertThat(sql.getAllValues()).hasSize(6).allSatisfy(s -> assertThat(s).contains("WHERE e.created_at >= ?"));

        sql = ArgumentCaptor.forClass(String.class);
        service.listPage(new KnowledgeOpsService.Query("a1", null, null, 7, null), "nearThreshold", 2, 10, dev);
        verify(jdbc, org.mockito.Mockito.times(2)).queryForList(sql.capture(), any(Object[].class));
        assertThat(sql.getValue()).contains("LIMIT 10 OFFSET 10").contains("WHERE e.created_at >= ?");
        assertThatThrownBy(() -> service.listPage(new KnowledgeOpsService.Query("a1", null, null, 7, null), "xx", 1, 10, dev))
                .hasMessageContaining("列表类型");
    }

    @Test
    @DisplayName("按知识库：命中算在 FAQ 所在库，未命中算在用到的库；只统计自己能看的智能体")
    void kbScope() {
        List<Object> args = new ArrayList<>();
        String w = KnowledgeOpsService.baseWhere(new KnowledgeOpsService.Scope(null, "kb1", List.of("a1"),
                LocalDateTime.now().minusDays(7), LocalDateTime.now(), List.of("api", "share")), args);
        assertThat(w).contains("e.hit_kb_id = ?").contains("e.kb_ids LIKE ?").contains("e.faq_outcome <> 'HIT'")
                .contains("e.agent_id IN (?)").contains("e.channel IN (?,?)");
        assertThat(args).contains("%,kb1,%", "a1", "api", "share");

        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb1");
        when(kbRepo.findById("kb1")).thenReturn(Optional.of(kb));
        when(auth.canViewKnowledgeBase(any(), any())).thenReturn(true);
        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenReturn(List.of("a1", "a2"));
        Agent a1 = new Agent();
        a1.setId("a1");
        Agent a2 = new Agent();
        a2.setId("a2");
        when(agentService.getById("a1")).thenReturn(Optional.of(a1));
        when(agentService.getById("a2")).thenReturn(Optional.of(a2));
        when(auth.canViewAgent(any(), eq(a1))).thenReturn(true);
        when(auth.canViewAgent(any(), eq(a2))).thenReturn(false);
        KnowledgeOpsService.Scope s = service.scope(new KnowledgeOpsService.Query(null, "kb1", null, 7, null), dev);
        assertThat(s.agentIds()).containsExactly("a1");
        assertThat(s.channels()).containsExactly("api", "share", "im");

        assertThatThrownBy(() -> service.scope(new KnowledgeOpsService.Query(null, "kb1", null, 7, "xx"), dev))
                .hasMessageContaining("渠道");
        when(auth.canViewKnowledgeBase(any(), any())).thenReturn(false);
        assertThatThrownBy(() -> service.scope(new KnowledgeOpsService.Query(null, "kb1", null, 7, null), dev))
                .hasMessageContaining("权限不足");
    }
}
