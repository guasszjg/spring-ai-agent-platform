package com.shimeta.service;

import com.shimeta.model.Agent;
import com.shimeta.model.AgentConversation;
import com.shimeta.model.AgentConversationMessage;
import com.shimeta.model.ConversationDetail;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeCorrection;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.model.UserRole;
import com.shimeta.rag.dto.CreateFaqRequest;
import com.shimeta.rag.dto.UpdateFaqRequest;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeCorrectionRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.security.CurrentActor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** v2.2 D：从对话日志纠错的提交、生效、撤销、权限和打码 */
class KnowledgeCorrectionServiceTest {

    private final KnowledgeCorrectionRepository repo = mock(KnowledgeCorrectionRepository.class);
    private final AgentService agentService = mock(AgentService.class);
    private final AgentConversationService conversationService = mock(AgentConversationService.class);
    private final KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
    private final KnowledgeFaqRepository faqRepo = mock(KnowledgeFaqRepository.class);
    private final KnowledgeBaseService kbService = mock(KnowledgeBaseService.class);
    private final ResourceAuthorizationService auth = mock(ResourceAuthorizationService.class);
    private final FaqDirectAnswerService direct = mock(FaqDirectAnswerService.class);
    private final FaqAliasService aliasService = mock(FaqAliasService.class);
    private final CurrentActor dev = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
    private final List<KnowledgeCorrection> saved = new ArrayList<>();
    private final List<AgentConversationMessage> messages = new ArrayList<>();
    private KnowledgeCorrectionService service;
    private KnowledgeFaq faq;
    private List<String> aliases;

    @BeforeEach
    void setUp() {
        Agent agent = new Agent();
        agent.setId("a1");
        agent.setName("广告机");
        agent.setKnowledgeBaseIds(List.of("kb1", "kb2"));
        when(agentService.getById("a1")).thenReturn(Optional.of(agent));
        when(auth.canViewAgent(any(), any())).thenReturn(true);
        when(auth.canViewKnowledgeBase(any(), any())).thenReturn(true);
        when(auth.canManageKnowledgeBase(any(), any())).thenReturn(true);
        for (String id : List.of("kb1", "kb2")) {
            KnowledgeBase kb = new KnowledgeBase();
            kb.setId(id);
            kb.setName("库" + id);
            kb.setProvider("SPRING_AI");
            when(kbRepo.findById(id)).thenReturn(Optional.of(kb));
        }
        AgentConversation conv = new AgentConversation();
        conv.setId("conv1");
        when(conversationService.getDetail(any(Agent.class), any(), eq("conv1")))
                .thenAnswer(inv -> Optional.of(new ConversationDetail(conv, messages)));
        message("m1", "user", "消费一元积几分？我的手机13812345678", null);
        message("m2", "assistant", "消费 1 元积 1 分。",
                "{\"status\":\"ok\",\"knowledgeBaseIds\":[\"kb1\"],\"knowledgeBaseSource\":\"agent\","
                        + "\"steps\":[{\"stage\":\"FAQ_DIRECT\",\"summary\":\"未命中：最高相似度 0.89 低于门槛 0.92\",\"detail\":{}}]}");

        faq = new KnowledgeFaq();
        faq.setId("f1");
        faq.setKnowledgeBaseId("kb1");
        faq.setQuestion("消费1元积几分？");
        faq.setAnswer("消费 1 元积 1 分，特价商品除外。");
        aliases = new ArrayList<>();
        when(kbService.getFaq(eq("kb1"), eq("f1"), any())).thenReturn(faq);
        when(faqRepo.findById("f1")).thenAnswer(inv -> Optional.ofNullable(faq));
        when(kbService.activeFaqAliases("f1")).thenAnswer(inv -> List.copyOf(aliases));
        when(kbService.updateFaq(eq("kb1"), eq("f1"), any(UpdateFaqRequest.class), any())).thenAnswer(inv -> {
            UpdateFaqRequest r = inv.getArgument(2);
            if (r.getAliases() != null) {
                aliases = new ArrayList<>(r.getAliases());
            }
            if (r.getAnswer() != null) {
                faq.setAnswer(r.getAnswer());
            }
            return faq;
        });
        when(aliasService.maxAliases()).thenReturn(5);
        when(repo.save(any())).thenAnswer(inv -> {
            KnowledgeCorrection c = inv.getArgument(0);
            if (c.getId() == null) {
                c.setId("kc" + saved.size());
                saved.add(c);
            }
            return c;
        });
        when(repo.findById(anyString())).thenAnswer(inv -> saved.stream()
                .filter(c -> c.getId().equals(inv.getArgument(0))).findFirst());
        when(repo.findByMessageIdOrderByCreatedAtDesc(anyString())).thenAnswer(inv -> saved.stream()
                .filter(c -> c.getMessageId().equals(inv.getArgument(0))).toList());
        when(direct.suggest(any(), anyString(), any(Integer.class))).thenReturn(List.of(
                new FaqDirectAnswerService.Suggestion(faq, 0.8997, "消费1元积几分？")));
        service = new KnowledgeCorrectionService(repo, agentService, conversationService, kbRepo, faqRepo, kbService,
                auth, direct, aliasService);
    }

    private void message(String id, String role, String content, String trace) {
        AgentConversationMessage m = new AgentConversationMessage();
        m.setId(id);
        m.setConversationId("conv1");
        m.setRole(role);
        m.setContent(content);
        m.setTraceJson(trace);
        messages.add(m);
    }

    private KnowledgeCorrectionService.CreateRequest req(String kind, String kb, String faqId, String alias, String answer,
                                                         boolean applyNow) {
        return new KnowledgeCorrectionService.CreateRequest(kind, kb, faqId, alias, null, answer, null, null, null, applyNow);
    }

    @Test
    @DisplayName("上下文：问题打码、只列链路记下的知识库、带推荐 FAQ")
    void contextUsesRecordedKbsAndMasks() {
        Map<String, Object> ctx = service.context("a1", "conv1", "m2", dev);
        assertThat(ctx.get("question")).isEqualTo("消费一元积几分？我的手机138****5678");
        assertThat(ctx.get("knowledgeBasesRecorded")).isEqualTo(true);
        List<?> kbs = (List<?>) ctx.get("knowledgeBases");
        assertThat(kbs).hasSize(1);
        assertThat(((Map<?, ?>) kbs.get(0)).get("id")).isEqualTo("kb1");
        assertThat((List<?>) ctx.get("suggestions")).hasSize(1);
        assertThat(ctx.get("defaultKind")).isEqualTo(KnowledgeCorrection.KIND_LINK_FAQ);
    }

    @Test
    @DisplayName("关联已有 FAQ：直接生效后加为相似问法，撤销时删掉这个问法")
    void linkFaqApplyAndRevert() {
        Map<String, Object> r = service.create("a1", "conv1", "m2",
                req("LINK_FAQ", "kb1", "f1", "消费一元积几分？", null, true), dev);
        assertThat(r.get("status")).isEqualTo(KnowledgeCorrection.APPLIED);
        assertThat(aliases).containsExactly("消费一元积几分？");

        service.revert((String) r.get("id"), false, dev);
        assertThat(aliases).isEmpty();
        assertThat(saved.get(0).getStatus()).isEqualTo(KnowledgeCorrection.REVERTED);
    }

    @Test
    @DisplayName("不能写入链路没用到的知识库；同一轮问答不能有两条进行中的纠错")
    void kbScopeAndOneActivePerMessage() {
        assertThatThrownBy(() -> service.create("a1", "conv1", "m2", req("LINK_FAQ", "kb2", "f1", null, null, false), dev))
                .hasMessageContaining("只能写入");
        service.create("a1", "conv1", "m2", req("LINK_FAQ", "kb1", "f1", null, null, false), dev);
        assertThat(saved.get(0).getStatus()).isEqualTo(KnowledgeCorrection.PENDING);
        assertThat(saved.get(0).getAliasText()).isEqualTo("消费一元积几分？我的手机138****5678");
        assertThatThrownBy(() -> service.create("a1", "conv1", "m2", req("IGNORE", null, null, null, null, false), dev))
                .hasMessageContaining("已经有纠错记录");
    }

    @Test
    @DisplayName("没有修改权限：只提交待审核，不写 FAQ；审核也被拒绝")
    void noManagePermissionStaysPending() {
        when(auth.canManageKnowledgeBase(any(), any())).thenReturn(false);
        Map<String, Object> r = service.create("a1", "conv1", "m2",
                req("FIX_ANSWER", "kb1", "f1", null, "消费 1 元积 1 分，特价、烟酒除外。", true), dev);
        assertThat(r.get("status")).isEqualTo(KnowledgeCorrection.PENDING);
        verify(kbService, never()).updateFaq(any(), any(), any(), any());
        assertThatThrownBy(() -> service.approve((String) r.get("id"), null, dev)).hasMessageContaining("权限不足");
    }

    @Test
    @DisplayName("修正答案：审核时可改字；生效后被别人改过，撤销要确认（force）")
    void fixAnswerRevertNeedsForceWhenChanged() {
        Map<String, Object> r = service.create("a1", "conv1", "m2",
                req("FIX_ANSWER", "kb1", "f1", null, "草稿答案", false), dev);
        service.approve((String) r.get("id"), new KnowledgeCorrectionService.ApproveRequest(null, null,
                "消费 1 元积 1 分，特价、烟酒除外。", null), dev);
        assertThat(faq.getAnswer()).isEqualTo("消费 1 元积 1 分，特价、烟酒除外。");

        faq.setAnswer("别人又改了一次");
        assertThatThrownBy(() -> service.revert((String) r.get("id"), false, dev))
                .isInstanceOf(KnowledgeCorrectionService.ChangedException.class);
        service.revert((String) r.get("id"), true, dev);
        assertThat(faq.getAnswer()).isEqualTo("消费 1 元积 1 分，特价商品除外。");
    }

    @Test
    @DisplayName("新建 FAQ：生效时创建，撤销时删除")
    void newFaqApplyAndRevert() {
        KnowledgeFaq created = new KnowledgeFaq();
        created.setId("f9");
        created.setKnowledgeBaseId("kb1");
        created.setQuestion("消费一元积几分？我的手机138****5678");
        created.setAnswer("新答案");
        when(kbService.createFaq(eq("kb1"), any(CreateFaqRequest.class), any())).thenReturn(created);
        when(faqRepo.findById("f9")).thenReturn(Optional.of(created));
        Map<String, Object> r = service.create("a1", "conv1", "m2", req("NEW_FAQ", "kb1", null, null, "新答案", true), dev);
        ArgumentCaptor<CreateFaqRequest> cap = ArgumentCaptor.forClass(CreateFaqRequest.class);
        verify(kbService).createFaq(eq("kb1"), cap.capture(), any());
        assertThat(cap.getValue().getQuestion()).doesNotContain("13812345678");
        assertThat(r.get("faqId")).isEqualTo("f9");
        service.revert((String) r.get("id"), false, dev);
        verify(kbService).deleteFaq("kb1", "f9", dev);
    }

    @Test
    @DisplayName("无需处理：记原因，可以重新打开后再纠错")
    void ignoreAndReopen() {
        Map<String, Object> r = service.create("a1", "conv1", "m2",
                new KnowledgeCorrectionService.CreateRequest("IGNORE", null, null, null, null, null, null, "CHITCHAT", null, null), dev);
        assertThat(r.get("status")).isEqualTo(KnowledgeCorrection.IGNORED);
        service.reopen((String) r.get("id"), dev);
        assertThat(saved.get(0).getStatus()).isEqualTo(KnowledgeCorrection.REOPENED);
        service.create("a1", "conv1", "m2", req("LINK_FAQ", "kb1", "f1", null, null, false), dev);
        assertThat(saved).hasSize(2);
    }

    @Test
    @DisplayName("旧日志没记下知识库：列出智能体当前绑定的库；打码规则")
    void legacyTraceAndMask() {
        messages.get(1).setTraceJson(null);
        Map<String, Object> ctx = service.context("a1", "conv1", "m2", dev);
        assertThat(ctx.get("knowledgeBasesRecorded")).isEqualTo(false);
        assertThat((List<?>) ctx.get("knowledgeBases")).hasSize(2);
        assertThat(KnowledgeCorrectionService.mask("身份证 11010119900307123X，邮箱 a.b@x.com"))
                .isEqualTo("身份证 [身份证号]，邮箱 [邮箱]");
        assertThat(KnowledgeCorrectionService.mask("消费10元积几分")).isEqualTo("消费10元积几分");
    }
}
