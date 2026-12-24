package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentQaCase;
import com.shimeta.model.AgentQaResult;
import com.shimeta.model.AgentQaRun;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeCorrection;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.UserRole;
import com.shimeta.repository.AgentQaCaseRepository;
import com.shimeta.repository.AgentQaResultRepository;
import com.shimeta.repository.AgentQaRunRepository;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeCorrectionRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** v2.2 F：智能体问答评测的题目、判定、运行、汇总和基线比较 */
class AgentQaEvalServiceTest {

    private final AgentQaCaseRepository caseRepo = mock(AgentQaCaseRepository.class);
    private final AgentQaRunRepository runRepo = mock(AgentQaRunRepository.class);
    private final AgentQaResultRepository resultRepo = mock(AgentQaResultRepository.class);
    private final AgentService agentService = mock(AgentService.class);
    private final ResourceAuthorizationService auth = mock(ResourceAuthorizationService.class);
    private final KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
    private final KnowledgeFaqRepository faqRepo = mock(KnowledgeFaqRepository.class);
    private final KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
    private final FaqDirectAnswerService direct = mock(FaqDirectAnswerService.class);
    private final FaqAliasService aliasService = mock(FaqAliasService.class);
    private final KnowledgeCorrectionRepository corrRepo = mock(KnowledgeCorrectionRepository.class);
    private final CurrentActor dev = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
    private final List<AgentQaCase> cases = new ArrayList<>();
    private final List<AgentQaRun> runs = new ArrayList<>();
    private final List<AgentQaResult> results = new ArrayList<>();
    private AgentQaEvalService service;
    private Agent agent;
    private KnowledgeFaq faq1;
    private KnowledgeFaq faq2;

    @BeforeEach
    void setUp() {
        agent = new Agent();
        agent.setId("a1");
        agent.setKnowledgeBaseIds(List.of("kb1"));
        agent.setFaqDirectAnswer(true);
        agent.setSystemPrompt("你是商场客服");
        agent.setToolsConfig("[{\"name\":\"time_get_current_time\"},{\"name\":\"mcp_mall_navigate\"},{\"name\":\"http_order\",\"enabled\":true}]");
        when(agentService.getById("a1")).thenReturn(Optional.of(agent));
        when(auth.canViewAgent(any(), any())).thenReturn(true);
        when(auth.canManageAgent(any(), any())).thenReturn(true);
        when(auth.canViewKnowledgeBase(any(), any())).thenReturn(true);
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb1");
        kb.setName("万象城");
        kb.setProvider("SPRING_AI");
        when(kbRepo.findById("kb1")).thenReturn(Optional.of(kb));
        faq1 = faq("f1", "消费1元积几分？", "消费 1 元积 1 分，特价商品除外。");
        faq2 = faq("f2", "停车怎么收费？", "首小时免费，之后每小时 10 元。");
        when(faqRepo.findEnabledByKnowledgeBaseIds(any())).thenReturn(List.of(faq1, faq2));
        when(faqRepo.findById("f1")).thenReturn(Optional.of(faq1));
        when(aliasService.activeAliasesOf("kb1")).thenReturn(Map.of("f1", List.of("消费一元积几分？")));

        when(caseRepo.save(any())).thenAnswer(inv -> {
            AgentQaCase c = inv.getArgument(0);
            if (c.getId() == null) {
                c.setId("c" + cases.size());
                c.setCreatedAt(LocalDateTime.now());
                cases.add(c);
            }
            return c;
        });
        when(caseRepo.findByAgentIdOrderByCreatedAtAsc("a1")).thenAnswer(inv -> List.copyOf(cases));
        when(caseRepo.countByAgentId("a1")).thenAnswer(inv -> (long) cases.size());
        when(runRepo.save(any())).thenAnswer(inv -> {
            AgentQaRun r = inv.getArgument(0);
            if (r.getId() == null) {
                r.setId("r" + runs.size());
                r.setCreatedAt(LocalDateTime.now().plusSeconds(runs.size()));
                runs.add(r);
            }
            return r;
        });
        when(runRepo.findById(anyString())).thenAnswer(inv -> runs.stream().filter(r -> r.getId().equals(inv.getArgument(0))).findFirst());
        when(runRepo.findByAgentIdAndStatusIn(eq("a1"), any())).thenAnswer(inv -> {
            Collection<String> st = inv.getArgument(1);
            return runs.stream().filter(r -> st.contains(r.getStatus())).toList();
        });
        when(runRepo.findTop30ByAgentIdOrderByCreatedAtDesc("a1")).thenAnswer(inv -> {
            List<AgentQaRun> l = new ArrayList<>(runs);
            java.util.Collections.reverse(l);
            return l;
        });
        when(resultRepo.save(any())).thenAnswer(inv -> {
            AgentQaResult r = inv.getArgument(0);
            if (r.getId() == null) {
                r.setId("s" + results.size());
                results.add(r);
            }
            return r;
        });
        when(resultRepo.findByRunIdOrderBySeqAsc(anyString())).thenAnswer(inv -> results.stream()
                .filter(r -> r.getRunId().equals(inv.getArgument(0))).toList());

        service = new AgentQaEvalService(caseRepo, runRepo, resultRepo, agentService, auth, kbRepo, faqRepo, kbService,
                direct, aliasService, corrRepo);
        service.dispatch = false;
    }

    private static KnowledgeFaq faq(String id, String q, String a) {
        KnowledgeFaq f = new KnowledgeFaq();
        f.setId(id);
        f.setKnowledgeBaseId("kb1");
        f.setQuestion(q);
        f.setAnswer(a);
        return f;
    }

    private AgentQaEvalService.CaseRequest req(String q, String path, String faqId, List<String> must, List<String> mustNot,
                                                boolean holdout) {
        return new AgentQaEvalService.CaseRequest(q, "积分", holdout, null, path, faqId, null, must, mustNot, "ANY", null, true);
    }

    private void matchHit(String question, KnowledgeFaq f, double sim) {
        when(direct.match(any(), eq(question), anyDouble())).thenReturn(new FaqDirectAnswerService.Outcome(
                new FaqDirectAnswerService.Match(f, "vector", sim, null, List.of(), List.of(), f.getQuestion()),
                "命中", sim, f.getQuestion(), 2));
    }

    private void matchMiss(String question) {
        when(direct.match(any(), eq(question), anyDouble())).thenReturn(new FaqDirectAnswerService.Outcome(
                null, "最高相似度 0.80 低于门槛 0.92", 0.8, "消费1元积几分？", 2));
    }

    @Test
    @DisplayName("只测匹配：应直答、反例、必含事实、保留问法分开统计、误直答")
    void matchRunJudgesAndSummarizes() {
        service.createCase("a1", req("消费1元积几分？", "FAQ", "f1", List.of("1 分", "特价|特惠"), null, false), dev);
        service.createCase("a1", req("花一块钱能积多少分", "FAQ", "f1", null, null, true), dev);
        service.createCase("a1", req("消费10元积几分？", "NOT_FAQ", null, null, null, false), dev);
        service.createCase("a1", req("海奈儿在哪", "ANY", null, null, null, false), dev);
        matchHit("消费1元积几分？", faq1, 1.0);
        matchMiss("花一块钱能积多少分");
        matchHit("消费10元积几分？", faq1, 0.94);
        matchMiss("海奈儿在哪");

        Map<String, Object> run = service.start("a1", new AgentQaEvalService.StartRequest("MATCH", "基线"), dev);
        service.run((String) run.get("id"));

        assertThat(results).extracting(AgentQaResult::getStatus)
                .containsExactly(AgentQaResult.PASS, AgentQaResult.FAIL, AgentQaResult.FAIL, AgentQaResult.REVIEW);
        assertThat(runs.get(0).getStatus()).isEqualTo(AgentQaRun.DONE);
        Map<String, Object> s = AgentQaEvalService.summary(results);
        assertThat(s.get("passRate")).isEqualTo(0.3333);
        assertThat(s.get("mainPassRate")).isEqualTo(0.5);
        assertThat(s.get("holdoutPassRate")).isEqualTo(0.0);
        assertThat(s.get("directs")).isEqualTo(2);
        assertThat(s.get("wrongDirect")).isEqualTo(1);
    }

    @Test
    @DisplayName("和基线比较：新增失败和修好的题；配置变了列出来")
    void compareWithBaseline() {
        service.createCase("a1", req("消费1元积几分？", "FAQ", "f1", null, null, false), dev);
        service.createCase("a1", req("花一块钱能积多少分", "FAQ", "f1", null, null, false), dev);
        matchHit("消费1元积几分？", faq1, 1.0);
        matchMiss("花一块钱能积多少分");
        String first = (String) service.start("a1", new AgentQaEvalService.StartRequest("MATCH", null), dev).get("id");
        service.run(first);

        matchMiss("消费1元积几分？");
        matchHit("花一块钱能积多少分", faq1, 0.95);
        agent.setFaqDirectThreshold(0.9);
        String second = (String) service.start("a1", new AgentQaEvalService.StartRequest("MATCH", null), dev).get("id");
        service.run(second);

        Map<String, Object> rep = service.report("a1", second, null, dev);
        @SuppressWarnings("unchecked")
        Map<String, Object> base = (Map<String, Object>) rep.get("baseline");
        assertThat(base.get("runId")).isEqualTo(first);
        assertThat((List<?>) base.get("newFailures")).hasSize(1);
        assertThat((List<?>) base.get("fixed")).hasSize(1);
        assertThat(String.valueOf(base.get("configChanges"))).contains("直答门槛");
    }

    @Test
    @DisplayName("判定：应拒答看固定回答或拒答用语；禁止事实；媒体")
    void judgeRules() {
        AgentQaResult r = new AgentQaResult();
        r.setPath(AgentQaEvalService.PATH_MODEL);
        r.setReply("抱歉，暂时没有找到这家店的信息。");
        r.setImageCount(0);
        r.setVideoCount(0);
        Map<String, Object> c = Map.of("expectPath", "REFUSE", "mustNotContain", List.of("B1|负一楼"), "expectMedia", "NO");
        List<AgentQaEvalService.Check> checks = AgentQaEvalService.judge(c, r, AgentQaRun.MODE_FULL, agent);
        assertThat(checks).allMatch(AgentQaEvalService.Check::ok);

        r.setReply("海奈儿在 B1 层地铁口旁。");
        checks = AgentQaEvalService.judge(c, r, AgentQaRun.MODE_FULL, agent);
        assertThat(checks).extracting(AgentQaEvalService.Check::name).containsExactly("应拒答", "禁止事实", "媒体");
        assertThat(checks.get(0).ok()).isFalse();
        assertThat(checks.get(1).ok()).isFalse();
    }

    @Test
    @DisplayName("完整问答只用没有副作用的内置工具；Excel 和文字解析")
    void toolsAndParsing() {
        List<String>[] t = AgentQaEvalService.toolsSplit(agent.getToolsConfig());
        assertThat(t[0]).containsExactly("time_get_current_time");
        assertThat(t[1]).containsExactly("mcp_mall_navigate", "http_order");
        assertThat(AgentQaEvalService.pathOf("应拒答")).isEqualTo("REFUSE");
        assertThat(AgentQaEvalService.split("1 分；特价\n烟酒")).containsExactly("1 分", "特价", "烟酒");
        assertThatThrownBy(() -> AgentQaEvalService.pathOf("随便")).isInstanceOf(IllegalArgumentException.class);
        assertThat(AgentQaEvalService.containsFact("首小时 免费", "首小时免费")).isTrue();
    }

    @Test
    @DisplayName("从 FAQ 生成（含相似问法、去重）、Excel 模板导回、从日志纠错加入")
    void sources() {
        Map<String, Object> r = service.fromFaq("a1", new AgentQaEvalService.FromFaqRequest("kb1", true, 10), dev);
        assertThat(r.get("created")).isEqualTo(3);
        assertThat(cases).extracting(AgentQaCase::getGroupName).containsExactly("消费1元积几分？", "消费1元积几分？", "停车怎么收费？");
        assertThat(service.fromFaq("a1", new AgentQaEvalService.FromFaqRequest("kb1", true, 10), dev).get("created")).isEqualTo(0);

        Map<String, Object> imp = service.importCases("a1", new ByteArrayInputStream(service.template()), dev);
        // 模板 4 行里「消费1元积几分？」已有，跳过
        assertThat(imp.get("created")).isEqualTo(3);
        assertThat(imp.get("skipped")).isEqualTo(1);
        assertThat(cases.stream().filter(c -> "EXCEL".equals(c.getSource())).map(AgentQaCase::getExpectPath))
                .containsExactly("FAQ", "NOT_FAQ", "REFUSE");

        KnowledgeCorrection k = new KnowledgeCorrection();
        k.setId("kc1");
        k.setAgentId("a1");
        k.setStatus(KnowledgeCorrection.APPLIED);
        k.setFaqId("f1");
        k.setQuestion("一块钱积几分");
        when(corrRepo.findById("kc1")).thenReturn(Optional.of(k));
        Map<String, Object> c = service.fromCorrection("kc1", dev);
        assertThat(c.get("expectFaqId")).isEqualTo("f1");
        assertThat(c.get("source")).isEqualTo("CORRECTION");
    }

    @Test
    @DisplayName("题目校验：期望和禁止冲突、不应直答不能指定 FAQ；同一智能体同时只跑一次")
    void validationAndSingleRun() {
        assertThatThrownBy(() -> service.createCase("a1", new AgentQaEvalService.CaseRequest("问", null, false, null, "FAQ", "f1",
                List.of("f1"), null, null, "ANY", null, true), dev)).hasMessageContaining("既是期望又是禁止");
        assertThatThrownBy(() -> service.createCase("a1", req("问", "NOT_FAQ", "f1", null, null, false), dev))
                .hasMessageContaining("不能再指定");
        service.createCase("a1", req("消费1元积几分？", "FAQ", null, null, null, false), dev);
        service.start("a1", new AgentQaEvalService.StartRequest("MATCH", null), dev);
        assertThatThrownBy(() -> service.start("a1", new AgentQaEvalService.StartRequest("MATCH", null), dev))
                .hasMessageContaining("正在评测");
    }
}
