package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.KnowledgeGenCandidate;
import com.shimeta.model.KnowledgeGenJob;
import com.shimeta.model.LlmProvider;
import com.shimeta.model.UserRole;
import com.shimeta.rag.dto.UpdateFaqRequest;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeFaqAliasRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.repository.KnowledgeGenCandidateRepository;
import com.shimeta.repository.KnowledgeGenJobRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** v2.1.0 C：AI 生成相似问法的过滤、解析、去重、冲突标记、断点续跑和审核 */
class AliasGenServiceTest {

    private final KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
    private final KnowledgeFaqRepository faqRepo = mock(KnowledgeFaqRepository.class);
    private final KnowledgeFaqAliasRepository aliasRepo = mock(KnowledgeFaqAliasRepository.class);
    private final KnowledgeGenJobRepository jobRepo = mock(KnowledgeGenJobRepository.class);
    private final KnowledgeGenCandidateRepository candRepo = mock(KnowledgeGenCandidateRepository.class);
    private final ResourceAuthorizationService auth = mock(ResourceAuthorizationService.class);
    private final LlmGatewayService gateway = mock(LlmGatewayService.class);
    private final KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
    private final FaqAliasService aliasService = mock(FaqAliasService.class);
    private final CurrentActor dev = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
    private final List<KnowledgeFaq> faqs = new ArrayList<>();
    private final Map<String, KnowledgeGenJob> jobs = new HashMap<>();
    private final List<KnowledgeGenCandidate> cands = new ArrayList<>();
    private AliasGenService service;

    @BeforeEach
    void setUp() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb1");
        when(kbRepo.findById("kb1")).thenReturn(Optional.of(kb));
        when(auth.canManageKnowledgeBase(any(), any())).thenReturn(true);
        when(auth.canViewKnowledgeBase(any(), any())).thenReturn(true);
        when(faqRepo.findByKnowledgeBaseId("kb1")).thenAnswer(inv -> List.copyOf(faqs));
        when(faqRepo.findByKnowledgeBaseIdAndIdIn(eq("kb1"), any())).thenAnswer(inv -> {
            Collection<String> ids = inv.getArgument(1);
            return faqs.stream().filter(f -> ids.contains(f.getId())).toList();
        });
        when(faqRepo.findById(anyString())).thenAnswer(inv -> faqs.stream().filter(f -> f.getId().equals(inv.getArgument(0))).findFirst());
        when(faqRepo.findIdAndQuestionByKnowledgeBaseId("kb1")).thenAnswer(inv ->
                faqs.stream().map(f -> new Object[]{f.getId(), f.getQuestion()}).toList());
        when(aliasRepo.findByKnowledgeBaseId("kb1")).thenReturn(List.of());
        when(aliasService.maxAliases()).thenReturn(5);
        when(aliasService.activeAliasesOf("kb1")).thenReturn(Map.of());
        when(kbService.activeFaqAliases(anyString())).thenReturn(List.of());
        when(jobRepo.save(any())).thenAnswer(inv -> {
            KnowledgeGenJob j = inv.getArgument(0);
            if (j.getId() == null) {
                j.setId("job" + jobs.size());
            }
            jobs.put(j.getId(), j);
            return j;
        });
        when(jobRepo.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(jobs.get(inv.<String>getArgument(0))));
        when(jobRepo.findByKnowledgeBaseIdAndKindAndStatusIn(any(), any(), any())).thenAnswer(inv ->
                jobs.values().stream().filter(KnowledgeGenJob::active).toList());
        when(candRepo.save(any())).thenAnswer(inv -> {
            KnowledgeGenCandidate c = inv.getArgument(0);
            if (c.getId() == null) {
                c.setId("c" + cands.size());
                cands.add(c);
            }
            return c;
        });
        when(candRepo.findStrictKeys(eq("kb1"), any(), anyString())).thenAnswer(inv -> cands.stream()
                .filter(c -> c.getTargetId().equals(inv.getArgument(2))).map(KnowledgeGenCandidate::getStrictKey).toList());
        when(candRepo.findAllById(any())).thenAnswer(inv -> {
            Collection<String> ids = inv.getArgument(0);
            return cands.stream().filter(c -> ids.contains(c.getId())).toList();
        });
        LlmProvider p = new LlmProvider();
        p.setId("p1");
        p.setName("后台通道");
        p.setBaseUrl("http://127.0.0.1:8000/v1");
        when(gateway.resolveBackgroundRoute(any(), any())).thenReturn(new LlmGatewayService.BackgroundRoute(p, "m1"));
        service = new AliasGenService(kbRepo, faqRepo, aliasRepo, jobRepo, candRepo, auth, gateway, kbService, aliasService);
        service.dispatch = false;
    }

    private KnowledgeFaq faq(String id, String q, String a) {
        KnowledgeFaq f = new KnowledgeFaq();
        f.setId(id);
        f.setKnowledgeBaseId("kb1");
        f.setQuestion(q);
        f.setAnswer(a);
        f.setEnabled(true);
        faqs.add(f);
        return f;
    }

    private void reply(String content) {
        when(gateway.completeOnce(any(LlmGatewayService.BackgroundRoute.class), any(), any(), anyInt()))
                .thenReturn(new LlmGatewayService.Completion(content, 100, 20, "后台通道", "m1"));
    }

    @Test
    @DisplayName("过滤：数字变了的、和原问题只差标点的、太长的、编号前缀都处理掉")
    void filterRules() {
        List<String> out = AliasGenService.filter("消费1元积几分？", List.of(
                "1. 消费一元能积多少分", "消费10元积几分", "消费1元，积几分", "\"花1块钱给几分\"", "积分", "x".repeat(80)));
        assertThat(out).containsExactly("消费一元能积多少分", "花1块钱给几分");
    }

    @Test
    @DisplayName("解析：编号对象、代码块包裹、只有一条时的数组；非 JSON 报错")
    void parseFormats() {
        assertThat(AliasGenService.parse("```json\n{\"1\":[\"a\",\"b\"],\"2\":[]}\n```", 2))
                .containsEntry(1, List.of("a", "b")).containsEntry(2, List.of());
        assertThat(AliasGenService.parse("<think>x</think>[\"甲\",\"乙\"]", 1)).containsEntry(1, List.of("甲", "乙"));
        assertThatThrownBy(() -> AliasGenService.parse("好的，下面是问法", 1)).hasMessageContaining("JSON");
    }

    @Test
    @DisplayName("执行：按批生成、去掉已有和重复的，和别的 FAQ 冲突的标出说明；从中断的那一批接着跑")
    void runGeneratesAndResumes() {
        String[] names = {"甲店", "乙店", "丙店", "丁店", "戊店", "己店", "庚店"};
        for (int i = 0; i < names.length; i++) {
            faq("f" + i, names[i] + "在哪", "答案" + i);
        }
        faq("f7", "迪奥在哪", "A区");
        when(kbService.activeFaqAliases("f0")).thenReturn(List.of("甲店在哪里"));
        reply("{\"1\":[\"甲店在哪里\",\"甲店在什么地方\",\"迪奥在哪\"],\"2\":[\"乙店怎么走\"]}");
        KnowledgeGenJob job = service.start("kb1", new AliasGenService.Selection(null, null, 3, null, null), dev);
        assertThat(job.getTotalUnits()).isEqualTo(8);

        service.run(job.getId());
        KnowledgeGenJob done = jobs.get(job.getId());
        assertThat(done.getStatus()).isEqualTo(KnowledgeGenJob.DONE);
        assertThat(done.getDoneUnits()).isEqualTo(8);
        List<String> f0 = cands.stream().filter(c -> c.getTargetId().equals("f0")).map(KnowledgeGenCandidate::getText).toList();
        assertThat(f0).containsExactly("甲店在什么地方", "迪奥在哪");
        KnowledgeGenCandidate conflict = cands.stream().filter(c -> c.getTargetId().equals("f0") && c.getText().equals("迪奥在哪"))
                .findFirst().orElseThrow();
        assertThat(conflict.getNote()).contains("迪奥在哪");
        assertThat(cands.stream().filter(c -> c.getTargetId().equals("f1")).map(KnowledgeGenCandidate::getText).toList())
                .containsExactly("乙店怎么走");

        // 断点续跑：从第 6 条接着跑，只调一次模型，同样的问法不会重复保存
        int before = cands.size();
        done.setStatus(KnowledgeGenJob.QUEUED);
        done.setDoneUnits(5);
        service.run(job.getId());
        assertThat(cands.size()).isEqualTo(before);
        assertThat(jobs.get(job.getId()).getDoneUnits()).isEqualTo(8);
        verify(gateway, org.mockito.Mockito.times(3)).completeOnce(any(LlmGatewayService.BackgroundRoute.class), any(), any(), anyInt());
    }

    @Test
    @DisplayName("模型返回非 JSON：这一批记为失败，任务继续，不抛异常")
    void nonJsonBatchFails() {
        faq("f1", "几点开门", "10点");
        reply("抱歉我不能");
        KnowledgeGenJob job = service.start("kb1", new AliasGenService.Selection(List.of("f1"), null, 3, null, null), dev);
        service.run(job.getId());
        KnowledgeGenJob done = jobs.get(job.getId());
        assertThat(done.getStatus()).isEqualTo(KnowledgeGenJob.FAILED);
        assertThat(done.getErrorMessage()).contains("JSON");
    }

    @Test
    @DisplayName("审核通过：合并进已有问法后走 FAQ 保存；FAQ 改过没确认的跳过；冲突的跳过并写明原因")
    void approveFlows() {
        KnowledgeFaq f = faq("f1", "几点开门", "10点");
        reply("[\"什么时候开门\",\"几点营业\"]");
        KnowledgeGenJob job = service.start("kb1", new AliasGenService.Selection(List.of("f1"), null, 3, null, null), dev);
        service.run(job.getId());
        assertThat(cands).hasSize(2);
        when(kbService.activeFaqAliases("f1")).thenReturn(List.of("开门时间"));

        // 改了答案：不确认就跳过
        f.setAnswer("9点半");
        Map<String, Object> r = service.approve("kb1", List.of(new AliasGenService.ApproveItem("c0", null)), false, dev);
        assertThat(r.get("approved")).isEqualTo(0);
        verify(kbService, never()).updateFaq(anyString(), anyString(), any(UpdateFaqRequest.class), any());

        // 确认后通过，可以改字
        r = service.approve("kb1", List.of(new AliasGenService.ApproveItem("c0", "啥时候开门"),
                new AliasGenService.ApproveItem("c1", null)), true, dev);
        assertThat(r.get("approved")).isEqualTo(2);
        verify(kbService).updateFaq(eq("kb1"), eq("f1"), org.mockito.ArgumentMatchers.argThat(
                (UpdateFaqRequest u) -> u.getAliases().equals(List.of("开门时间", "啥时候开门", "几点营业"))), eq(dev));
        assertThat(cands.get(0).getStatus()).isEqualTo(KnowledgeGenCandidate.APPROVED);
        assertThat(cands.get(0).getText()).isEqualTo("啥时候开门");
    }

    @Test
    @DisplayName("同一个知识库同时只能有一个生成任务；相似问法已满的 FAQ 不再生成")
    void oneJobAtATimeAndSkipFull() {
        faq("f1", "几点开门", "10点");
        faq("f2", "几点关门", "22点");
        when(aliasService.activeAliasesOf("kb1")).thenReturn(Map.of("f2", List.of("a", "b", "c", "d", "e")));
        Map<String, Object> est = service.estimate("kb1", new AliasGenService.Selection(null, null, 3, null, null), dev);
        assertThat(est).containsEntry("count", 1).containsEntry("skippedFull", 1).containsEntry("local", true);
        service.start("kb1", new AliasGenService.Selection(null, null, 3, null, null), dev);
        assertThatThrownBy(() -> service.start("kb1", new AliasGenService.Selection(null, null, 3, null, null), dev))
                .hasMessageContaining("正在生成");
    }
}
