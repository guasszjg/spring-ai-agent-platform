package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeDocumentChunk;
import com.shimeta.model.KnowledgeGenCandidate;
import com.shimeta.model.KnowledgeGenJob;
import com.shimeta.model.LlmProvider;
import com.shimeta.model.UserRole;
import com.shimeta.rag.SpringAiKnowledgeBaseProvider;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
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
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** v2.1.0 C 第二步：文档分块补充索引的过滤、生成、审核、撤销和文档重建后重挂 */
class ChunkIndexGenServiceTest {

    private final KnowledgeBaseRepository kbRepo = mock(KnowledgeBaseRepository.class);
    private final KnowledgeDocumentRepository docRepo = mock(KnowledgeDocumentRepository.class);
    private final KnowledgeDocumentChunkRepository chunkRepo = mock(KnowledgeDocumentChunkRepository.class);
    private final KnowledgeGenJobRepository jobRepo = mock(KnowledgeGenJobRepository.class);
    private final KnowledgeGenCandidateRepository candRepo = mock(KnowledgeGenCandidateRepository.class);
    private final ResourceAuthorizationService auth = mock(ResourceAuthorizationService.class);
    private final LlmGatewayService gateway = mock(LlmGatewayService.class);
    private final SpringAiKnowledgeBaseProvider provider = mock(SpringAiKnowledgeBaseProvider.class);
    private final CurrentActor dev = new CurrentActor("u1", "dev", UserRole.DEVELOPER);
    private final List<KnowledgeDocumentChunk> chunks = new ArrayList<>();
    private final Map<String, KnowledgeGenJob> jobs = new HashMap<>();
    private final List<KnowledgeGenCandidate> cands = new ArrayList<>();
    private ChunkIndexGenService service;

    @BeforeEach
    void setUp() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb1");
        kb.setProvider("SPRING_AI");
        when(kbRepo.findById("kb1")).thenReturn(Optional.of(kb));
        when(auth.canManageKnowledgeBase(any(), any())).thenReturn(true);
        when(auth.canViewKnowledgeBase(any(), any())).thenReturn(true);
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setId("d1");
        doc.setKnowledgeBaseId("kb1");
        doc.setExternalDocId("ext1");
        doc.setName("商场手册.pdf");
        when(docRepo.findById("d1")).thenReturn(Optional.of(doc));
        when(docRepo.findByExternalDocId("ext1")).thenReturn(Optional.of(doc));
        when(chunkRepo.findByDocumentIdOrderByChunkIndexAsc("ext1")).thenAnswer(inv -> List.copyOf(chunks));
        when(chunkRepo.findAllById(any())).thenAnswer(inv -> {
            Collection<String> ids = inv.getArgument(0);
            return chunks.stream().filter(c -> ids.contains(c.getId())).toList();
        });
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
        when(candRepo.findByDocumentIdAndKind(eq("ext1"), any())).thenAnswer(inv -> List.copyOf(cands));
        when(candRepo.findAllById(any())).thenAnswer(inv -> {
            Collection<String> ids = inv.getArgument(0);
            return cands.stream().filter(c -> ids.contains(c.getId())).toList();
        });
        when(provider.createIndexChunk(any(), anyString())).thenAnswer(inv -> "idx-" + inv.<String>getArgument(1).hashCode());
        LlmProvider p = new LlmProvider();
        p.setId("p1");
        p.setName("后台");
        p.setBaseUrl("https://api.example.com/v1");
        when(gateway.resolveBackgroundRoute(any(), any())).thenReturn(new LlmGatewayService.BackgroundRoute(p, "m1"));
        service = new ChunkIndexGenService(kbRepo, docRepo, chunkRepo, jobRepo, candRepo, auth, gateway, provider);
        service.dispatch = false;
    }

    private KnowledgeDocumentChunk chunk(String id, String content) {
        KnowledgeDocumentChunk c = new KnowledgeDocumentChunk();
        c.setId(id);
        c.setKnowledgeBaseId("kb1");
        c.setDocumentId("ext1");
        c.setContent(content);
        c.setEnabled(true);
        chunks.add(c);
        return c;
    }

    @Test
    @DisplayName("过滤：问题里的数字必须在原文里出现过，太短的去掉")
    void filterNumbersMustExistInText() {
        assertThat(ChunkIndexGenService.filter("停车每小时 10 元，首小时免费", List.of("停车怎么收费", "停车每小时10元吗",
                "停车每小时20元吗", "停车"))).containsExactly("停车怎么收费", "停车每小时10元吗");
    }

    @Test
    @DisplayName("生成、通过建索引项、撤销删掉索引项；Dify 知识库不支持")
    void generateApproveRevoke() {
        chunk("k1", "本商场营业时间为每天上午十点至晚上十点，节假日照常营业。");
        chunk("k2", "短");
        when(gateway.completeOnce(any(LlmGatewayService.BackgroundRoute.class), any(), any(), anyInt()))
                .thenReturn(new LlmGatewayService.Completion("{\"1\":[\"商场几点开门\",\"节假日营业吗\"]}", 50, 10, "后台", "m1"));
        Map<String, Object> est = service.estimate("kb1", new ChunkIndexGenService.StartRequest("d1", 2, null, null), dev);
        assertThat(est).containsEntry("count", 1).containsEntry("local", false);
        KnowledgeGenJob job = service.start("kb1", new ChunkIndexGenService.StartRequest("d1", 2, null, null), dev);
        service.run(job.getId());
        assertThat(jobs.get(job.getId()).getStatus()).isEqualTo(KnowledgeGenJob.DONE);
        assertThat(cands).extracting(KnowledgeGenCandidate::getText).containsExactly("商场几点开门", "节假日营业吗");
        assertThat(cands.get(0).getDocumentId()).isEqualTo("ext1");

        Map<String, Object> r = service.approve("kb1", List.of(new AliasGenService.ApproveItem("c0", "商场早上几点开门")), dev);
        assertThat(r.get("approved")).isEqualTo(1);
        verify(provider).createIndexChunk(chunks.get(0), "商场早上几点开门");
        assertThat(cands.get(0).getStatus()).isEqualTo(KnowledgeGenCandidate.APPROVED);
        assertThat(cands.get(0).getIndexChunkId()).isNotNull();

        String indexId = cands.get(0).getIndexChunkId();
        assertThat(service.revoke("kb1", List.of("c0"), dev)).isEqualTo(1);
        verify(provider).deleteIndexChunk(indexId);
        assertThat(cands.get(0).getStatus()).isEqualTo(KnowledgeGenCandidate.DISCARDED);

        // 已生成过的分块不再进入新任务
        assertThat(service.estimate("kb1", new ChunkIndexGenService.StartRequest("d1", 2, null, null), dev)).containsEntry("count", 0);
    }

    @Test
    @DisplayName("文档重建后：内容相同的分块重新挂上已通过的索引项，找不到的标为失效")
    void relinkAfterRebuild() {
        KnowledgeDocumentChunk old = chunk("k1", "本商场营业时间为每天上午十点至晚上十点，节假日照常营业。");
        KnowledgeGenCandidate a = new KnowledgeGenCandidate();
        a.setId("ca");
        a.setTargetId("k1");
        a.setDocumentId("ext1");
        a.setText("几点开门");
        a.setSourceHash(ChunkIndexGenService.sourceHash(old));
        a.setStatus(KnowledgeGenCandidate.APPROVED);
        cands.add(a);
        KnowledgeGenCandidate b = new KnowledgeGenCandidate();
        b.setId("cb");
        b.setTargetId("k9");
        b.setDocumentId("ext1");
        b.setText("别的");
        b.setSourceHash("gone");
        b.setStatus(KnowledgeGenCandidate.PENDING);
        cands.add(b);

        KnowledgeDocumentChunk fresh = new KnowledgeDocumentChunk();
        fresh.setId("new1");
        fresh.setDocumentId("ext1");
        fresh.setContent(old.getContent());
        service.onRebuilt(new SpringAiKnowledgeBaseProvider.DocumentChunksRebuiltEvent("kb1", "ext1", List.of(fresh)));

        assertThat(a.getTargetId()).isEqualTo("new1");
        verify(provider).createIndexChunk(fresh, "几点开门");
        assertThat(b.getStatus()).isEqualTo(KnowledgeGenCandidate.DISCARDED);
        assertThat(b.getNote()).contains("失效");
    }

    @Test
    @DisplayName("Dify 知识库不支持补充索引")
    void difyRejected() {
        KnowledgeBase dify = new KnowledgeBase();
        dify.setId("kb2");
        dify.setProvider("DIFY");
        when(kbRepo.findById("kb2")).thenReturn(Optional.of(dify));
        assertThatThrownBy(() -> service.estimate("kb2", new ChunkIndexGenService.StartRequest("d1", 2, null, null), dev))
                .hasMessageContaining("Dify");
    }
}
