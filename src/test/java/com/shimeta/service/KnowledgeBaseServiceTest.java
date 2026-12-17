package com.shimeta.service;

import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocument;
import com.shimeta.model.KnowledgeFaq;
import com.shimeta.rag.KnowledgeBaseProvider;
import com.shimeta.rag.dto.CreateFaqRequest;
import com.shimeta.rag.dto.CreateKnowledgeBaseRequest;
import com.shimeta.rag.dto.DifyDatasetDto;
import com.shimeta.rag.dto.DifyDocumentDto;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentRepository;
import com.shimeta.repository.KnowledgeFaqRepository;
import com.shimeta.repository.ResourceGrantRepository;
import com.shimeta.model.KnowledgeIndexVersion;
import com.shimeta.model.KnowledgeSourceRevision;
import com.shimeta.rag.RetrievedChunk;
import com.shimeta.rag.dto.RetrievalTestRequest;
import com.shimeta.rag.engine.RetrievalRequest;
import com.shimeta.rag.engine.RetrievalResult;
import com.shimeta.repository.KnowledgeIndexVersionRepository;
import com.shimeta.repository.KnowledgeSourceRevisionRepository;
import com.shimeta.storage.ObjectStorageService;
import com.shimeta.security.CurrentActor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class KnowledgeBaseServiceTest {

    @Mock
    private KnowledgeBaseRepository knowledgeBaseRepository;

    @Mock
    private KnowledgeDocumentRepository documentRepository;

    @Mock
    private KnowledgeFaqRepository faqRepository;

    @Mock
    private ResourceAuthorizationService resourceAuthorizationService;

    @Mock
    private ResourceGrantRepository resourceGrantRepository;

    @Mock
    private KnowledgeBaseProvider difyProvider;

    @Mock
    private KnowledgeBaseProvider springAiProvider;

    @Mock
    private OwnerNameResolver ownerNameResolver;

    @Mock
    private ObjectStorageService objectStorageService;

    @Mock
    private KnowledgeSourceRevisionRepository sourceRevisionRepository;

    @Mock
    private KnowledgeIndexVersionRepository indexVersionRepository;

    private KnowledgeBaseService knowledgeBaseService;

    @BeforeEach
    void setUp() {
        CurrentActor.clear();
        when(difyProvider.getProviderType()).thenReturn("DIFY");
        when(springAiProvider.getProviderType()).thenReturn("SPRING_AI");
        lenient().when(resourceAuthorizationService.canViewKnowledgeBase(any(), any())).thenReturn(true);
        knowledgeBaseService = new KnowledgeBaseService(
                knowledgeBaseRepository,
                documentRepository,
                faqRepository,
                resourceAuthorizationService,
                resourceGrantRepository,
                List.of(difyProvider, springAiProvider),
                new ObjectMapper(),
                ownerNameResolver,
                objectStorageService,
                sourceRevisionRepository,
                indexVersionRepository,
                null
        );
    }

    @AfterEach
    void tearDown() {
        CurrentActor.clear();
    }

    @Test
    void createKnowledgeBase_rejectsDifyWhenEngineNotConfigured() {
        CreateKnowledgeBaseRequest req = new CreateKnowledgeBaseRequest();
        req.setName("未配置引擎的知识库");
        req.setProvider("DIFY");
        when(difyProvider.getBaseUrl()).thenReturn("");

        assertThatThrownBy(() -> knowledgeBaseService.createKnowledgeBase(req))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Dify 引擎未配置");
        verify(knowledgeBaseRepository, never()).save(any(KnowledgeBase.class));
    }

    @Test
    void createKnowledgeBase_createsExternalDatasetAndPersistsLocal() {
        CreateKnowledgeBaseRequest req = new CreateKnowledgeBaseRequest();
        req.setName("企业售后知识库");
        req.setDescription("提供常见硬件与软件故障指引");
        req.setProvider("DIFY");
        when(difyProvider.getBaseUrl()).thenReturn("http://dify.example.com/v1");

        DifyDatasetDto difyDto = new DifyDatasetDto();
        difyDto.setId("dify-ds-001");
        difyDto.setName("企业售后知识库");

        when(difyProvider.createDataset(eq("企业售后知识库"), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(difyDto);
        when(knowledgeBaseRepository.save(any(KnowledgeBase.class))).thenAnswer(i -> {
            KnowledgeBase kb = i.getArgument(0);
            kb.setId("kb-test-1");
            return kb;
        });

        KnowledgeBase result = knowledgeBaseService.createKnowledgeBase(req);

        assertThat(result).isNotNull();
        assertThat(result.getName()).isEqualTo("企业售后知识库");
        assertThat(result.getExternalDatasetId()).isEqualTo("dify-ds-001");
        assertThat(result.getProvider()).isEqualTo("DIFY");
        verify(knowledgeBaseRepository).save(any(KnowledgeBase.class));
    }

    @Test
    void uploadDocuments_validatesBatchCountAndFileExtensions() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb-1");
        kb.setExternalDatasetId("dify-1");
        kb.setProvider("DIFY");

        when(knowledgeBaseRepository.findById("kb-1")).thenReturn(Optional.of(kb));
        when(resourceAuthorizationService.canManageKnowledgeBase(any(), any())).thenReturn(true);

        // 1. 测试超过 5 个文件限制
        List<MultipartFile> sixFiles = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            sixFiles.add(new MockMultipartFile("files", "file" + i + ".pdf", "application/pdf", "content".getBytes()));
        }
        assertThatThrownBy(() -> knowledgeBaseService.uploadDocuments("kb-1", sixFiles))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("每批最多允许上传 5 个文件");

        // 2. 测试不支持的文件格式 (如 .exe)
        List<MultipartFile> invalidExtFiles = List.of(
                new MockMultipartFile("files", "danger.exe", "application/octet-stream", "content".getBytes())
        );
        assertThatThrownBy(() -> knowledgeBaseService.uploadDocuments("kb-1", invalidExtFiles))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不受支持");

        // 3. Dify 知识库由 Dify 分块：不支持自定义分块和预览；参数不合法时先报参数错误
        List<MultipartFile> one = List.of(new MockMultipartFile("files", "a.txt", "text/plain", "hello".getBytes()));
        assertThatThrownBy(() -> knowledgeBaseService.uploadDocuments("kb-1", one, "{\"childSize\":500}", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不支持自定义分块");
        assertThatThrownBy(() -> knowledgeBaseService.uploadDocuments("kb-1", one, "{\"childSize\":5}", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("子块大小");
        assertThatThrownBy(() -> knowledgeBaseService.previewDocumentChunks("kb-1", one.get(0), null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不支持预览");
    }

    @Test
    void createFaq_persistsAndSyncsToProvider() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb-faq-1");
        kb.setExternalDatasetId("dify-ds-faq");
        kb.setProvider("DIFY");

        when(knowledgeBaseRepository.findById("kb-faq-1")).thenReturn(Optional.of(kb));
        when(resourceAuthorizationService.canManageKnowledgeBase(any(), any())).thenReturn(true);

        DifyDocumentDto difyDoc = new DifyDocumentDto();
        difyDoc.setId("dify-doc-faq-999");
        when(difyProvider.syncFaqDocument(eq("dify-ds-faq"), any(), eq("如何重置密码？"), eq("请在个人设置页面点击重置密码。"), eq("账号管理")))
                .thenReturn(difyDoc);

        when(faqRepository.save(any(KnowledgeFaq.class))).thenAnswer(i -> {
            KnowledgeFaq f = i.getArgument(0);
            f.setId("faq-test-1");
            return f;
        });

        CreateFaqRequest req = new CreateFaqRequest();
        req.setQuestion("如何重置密码？");
        req.setAnswer("请在个人设置页面点击重置密码。");
        req.setCategory("账号管理");
        req.setContentType("TEXT");

        KnowledgeFaq result = knowledgeBaseService.createFaq("kb-faq-1", req);

        assertThat(result).isNotNull();
        assertThat(result.getQuestion()).isEqualTo("如何重置密码？");
        assertThat(result.getExternalDocId()).isEqualTo("dify-doc-faq-999");
        verify(faqRepository).save(any(KnowledgeFaq.class));
    }

    @Test
    void buildRetrievalContext_mergesRetrievedChunks() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb-1");
        kb.setName("售后手册");
        kb.setEnabled(true);
        kb.setProvider("DIFY");
        kb.setExternalDatasetId("ds-1");

        when(knowledgeBaseRepository.findById("kb-1")).thenReturn(Optional.of(kb));
        when(difyProvider.retrieve(eq("ds-1"), any(RetrievalRequest.class))).thenReturn(List.of(
                new com.shimeta.rag.RetrievedChunk("长按电源键 10 秒", "手册.pdf", 0.9)
        ));

        String context = knowledgeBaseService.buildRetrievalContext(List.of("kb-1"), "怎么重启设备");

        assertThat(context).contains("【知识库检索结果】");
        assertThat(context).contains("手册.pdf");
        assertThat(context).contains("长按电源键 10 秒");
    }

    @Test
    void createKnowledgeBase_unsupportedProvider_throwsIllegalArgumentException() {
        CreateKnowledgeBaseRequest req = new CreateKnowledgeBaseRequest();
        req.setName("测试未知引擎");
        req.setProvider("UNSUPPORTED_ENGINE");

        assertThatThrownBy(() -> knowledgeBaseService.createKnowledgeBase(req))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未知的知识库类型");
    }

    @Test
    void displayHost_readsHostFromDifyBaseUrl() {
        assertThat(KnowledgeBaseService.displayHost("http://dify.example.com/v1")).isEqualTo("dify.example.com");
        assertThat(KnowledgeBaseService.displayHost("")).isEmpty();
    }

    @Test
    void getEngineInfo_usesProviderBaseUrl() {
        when(difyProvider.getBaseUrl()).thenReturn("http://dify.example.com/v1");
        var info = knowledgeBaseService.getEngineInfo();
        assertThat(info.isConfigured()).isTrue();
        assertThat(info.getHost()).isEqualTo("dify.example.com");
    }

    @Test
    void syncFromDify_reportsLocalDatasetsMissingOnCurrentEngine() {
        DifyDatasetDto remote = new DifyDatasetDto();
        remote.setId("ds-new");
        remote.setName("新实例知识库");
        when(difyProvider.listExternalDatasets()).thenReturn(List.of(remote));
        when(difyProvider.listDocuments("ds-new", 1, 100)).thenReturn(List.of());
        when(knowledgeBaseRepository.findByExternalDatasetId("ds-new")).thenReturn(Optional.empty());
        when(knowledgeBaseRepository.save(any(KnowledgeBase.class))).thenAnswer(i -> {
            KnowledgeBase kb = i.getArgument(0);
            if (kb.getId() == null) {
                kb.setId("kb-imported");
            }
            return kb;
        });
        when(documentRepository.countByKnowledgeBaseId(any())).thenReturn(0L);

        KnowledgeBase stale = new KnowledgeBase();
        stale.setId("kb-old");
        stale.setName("旧服务器知识库");
        stale.setProvider("DIFY");
        stale.setExternalDatasetId("ds-old");
        KnowledgeBase imported = new KnowledgeBase();
        imported.setId("kb-imported");
        imported.setName("新实例知识库");
        imported.setProvider("DIFY");
        imported.setExternalDatasetId("ds-new");
        when(knowledgeBaseRepository.findByProvider("DIFY")).thenReturn(List.of(stale, imported));

        Map<String, Object> result = knowledgeBaseService.syncFromDify();

        assertThat(result.get("importedKnowledgeBases")).isEqualTo(1);
        assertThat(result.get("staleCount")).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, String>> staleList = (List<Map<String, String>>) result.get("staleKnowledgeBases");
        assertThat(staleList).hasSize(1);
        assertThat(staleList.get(0).get("id")).isEqualTo("kb-old");
    }

    @Test
    void buildRetrievalContext_skipsDisabledOrMissingDataset() {
        KnowledgeBase disabled = new KnowledgeBase();
        disabled.setId("kb-off");
        disabled.setEnabled(false);
        disabled.setExternalDatasetId("ds-off");
        disabled.setProvider("DIFY");

        when(knowledgeBaseRepository.findById("kb-off")).thenReturn(Optional.of(disabled));

        String context = knowledgeBaseService.buildRetrievalContext(List.of("kb-off"), "任意问题");
        assertThat(context).isEmpty();
    }

    @Test
    void uploadDocuments_archivesFileToObjectStorageAndCreatesRevision() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb-f8");
        kb.setName("快照测试库");
        kb.setProvider("DIFY");
        kb.setExternalDatasetId("ds-f8");
        when(knowledgeBaseRepository.findById("kb-f8")).thenReturn(Optional.of(kb));
        when(resourceAuthorizationService.canManageKnowledgeBase(any(), eq(kb))).thenReturn(true);

        DifyDocumentDto difyDoc = new DifyDocumentDto();
        difyDoc.setId("ext-doc-1");
        difyDoc.setIndexingStatus("completed");
        difyDoc.setWordCount(100L);
        difyDoc.setTokens(50L);
        when(difyProvider.uploadDocument(eq("ds-f8"), any())).thenReturn(difyDoc);

        when(documentRepository.save(any(KnowledgeDocument.class))).thenAnswer(i -> {
            KnowledgeDocument doc = i.getArgument(0);
            if (doc.getId() == null) {
                doc.setId("doc-f8-1");
            }
            return doc;
        });
        when(objectStorageService.putObject(anyString(), any(InputStream.class), anyLong(), any()))
                .thenReturn("abc123sha256hash");
        when(sourceRevisionRepository.save(any(KnowledgeSourceRevision.class))).thenAnswer(i -> {
            KnowledgeSourceRevision rev = i.getArgument(0);
            rev.setId("ksr-f8-1");
            return rev;
        });

        MockMultipartFile file = new MockMultipartFile("files", "guide.md", "text/markdown", "# Guide Content".getBytes());
        List<KnowledgeDocument> uploaded = knowledgeBaseService.uploadDocuments("kb-f8", List.of(file));

        assertThat(uploaded).hasSize(1);
        KnowledgeDocument doc = uploaded.get(0);
        assertThat(doc.getName()).isEqualTo("guide.md");
        assertThat(doc.getSha256()).isEqualTo("abc123sha256hash");
        assertThat(doc.getCurrentRevisionId()).isEqualTo("ksr-f8-1");
        assertThat(doc.getObjectKey()).contains("kb/kb-f8/docs/doc-f8-1/guide.md");
        verify(objectStorageService).putObject(anyString(), any(InputStream.class), eq(file.getSize()), eq("text/markdown"));
        verify(sourceRevisionRepository).save(any(KnowledgeSourceRevision.class));
    }

    @Test
    void testRetrieval_resolvesEngineAndReturnsEvidenceResult() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb-test-recall");
        kb.setName("召回测试知识库");
        kb.setProvider("DIFY");
        kb.setExternalDatasetId("ds-recall");
        kb.setTopK(3);
        kb.setScoreThreshold(0.6);
        kb.setSearchMethod("hybrid_search");
        when(knowledgeBaseRepository.findById("kb-test-recall")).thenReturn(Optional.of(kb));

        RetrievedChunk chunk = RetrievedChunk.builder()
                .content("召回内容段落测试")
                .sourceName("测试规范.md")
                .score(0.89)
                .chunkId("seg-1")
                .tokenCount(64)
                .vectorScore(0.92)
                .keywordScore(0.81)
                .build();
        when(difyProvider.retrieve(eq("ds-recall"), any(RetrievalRequest.class)))
                .thenReturn(List.of(chunk));

        RetrievalTestRequest req = new RetrievalTestRequest();
        req.setQuery("如何进行故障排查？");
        req.setTopK(5);
        req.setScoreThreshold(0.4);

        RetrievalResult result = knowledgeBaseService.testRetrieval("kb-test-recall", req);

        assertThat(result.query()).isEqualTo("如何进行故障排查？");
        assertThat(result.chunks()).hasSize(1);
        assertThat(result.chunks().get(0).content()).isEqualTo("召回内容段落测试");
        assertThat(result.chunks().get(0).score()).isEqualTo(0.89);
        assertThat(result.engineResolution().effectiveEngine().name()).isEqualTo("DIFY");
        assertThat(result.engineResolution().source()).isEqualTo("L2_KB_BINDING");
        assertThat(result.latencyMs()).isGreaterThanOrEqualTo(0);
        assertThat(result.metrics().get("topK")).isEqualTo(5);
        assertThat(result.metrics().get("totalHits")).isEqualTo(1);
    }

    @Test
    void getIndexVersions_autoInitializesV1WhenEmpty() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb-v-init");
        kb.setName("版本初始化库");
        kb.setProvider("DIFY");
        kb.setExternalDatasetId("ds-v-init");
        kb.setSearchMethod("hybrid_search");
        kb.setTopK(3);
        when(knowledgeBaseRepository.findById("kb-v-init")).thenReturn(Optional.of(kb));
        when(indexVersionRepository.findByKnowledgeBaseIdOrderByVersionNoDesc("kb-v-init"))
                .thenReturn(List.of());
        when(indexVersionRepository.save(any(KnowledgeIndexVersion.class))).thenAnswer(i -> {
            KnowledgeIndexVersion v = i.getArgument(0);
            v.setId("kiv-v1");
            return v;
        });

        List<KnowledgeIndexVersion> versions = knowledgeBaseService.getIndexVersions("kb-v-init");

        assertThat(versions).hasSize(1);
        KnowledgeIndexVersion v1 = versions.get(0);
        assertThat(v1.getVersionNo()).isEqualTo(1);
        assertThat(v1.getStatus()).isEqualTo("READY");
        assertThat(v1.getEngineType()).isEqualTo("DIFY");
        verify(knowledgeBaseRepository).save(kb);
        assertThat(kb.getActiveIndexVersionId()).isEqualTo("kiv-v1");
    }

    @Test
    void getCostStats_computesAccurateGovernanceMetrics() {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb-cost-1");
        kb.setName("成本治理库");
        kb.setProvider("SPRING_AI");
        kb.setEmbeddingTokens(1_000_000L); // 1M tokens -> 0.5元
        kb.setRetrievalTokens(20_000L);
        kb.setRerankCalls(200L);
        kb.setRerankTokens(1_200_000L);    // 1.2M tokens -> 0.6元
        when(knowledgeBaseRepository.findById("kb-cost-1")).thenReturn(Optional.of(kb));

        com.shimeta.rag.dto.KnowledgeCostStatsDto stats =
                knowledgeBaseService.getCostStats("kb-cost-1");

        assertThat(stats).isNotNull();
        assertThat(stats.knowledgeBaseId()).isEqualTo("kb-cost-1");
        assertThat(stats.embeddingTokens()).isEqualTo(1_000_000L);
        assertThat(stats.embeddingCostYuan()).isEqualTo(0.5);
        assertThat(stats.rerankCalls()).isEqualTo(200L);
        assertThat(stats.rerankCostYuan()).isEqualTo(0.6);
        assertThat(stats.estimatedCostYuan()).isEqualTo(1.1);
        assertThat(stats.formatSupport()).containsKey("supportedFormats");
    }

    @Test
    void buildRetrievalReturnsImagesOfTopRankedFaqOnly() {
        stubRetrieval(List.of(
                faqChunk("faq_low", 0.70),
                docChunk("doc_1", 0.95),
                faqChunk("faq_top", 0.85)));
        // 普通文档切片也会先按 documentId 查一次 FAQ（查不到）
        when(faqRepository.findByExternalDocId("doc_1")).thenReturn(Optional.empty());
        when(faqRepository.findByExternalDocId("faq_top"))
                .thenReturn(Optional.of(faqWithImages("kb-img", "[\"/uploads/knowledge/a.png\",\"/uploads/knowledge/b.png\"]")));

        KnowledgeBaseService.RetrievalContext result = knowledgeBaseService.buildRetrieval(List.of("kb-img"), "公司位置");

        assertThat(result.text()).contains("【知识库检索结果】");
        assertThat(result.faqImages()).containsExactly("/uploads/knowledge/a.png", "/uploads/knowledge/b.png");
        verify(faqRepository, never()).findByExternalDocId("faq_low");
    }

    @Test
    void buildRetrievalSkipsImagesWhenTopFaqHasNoneOrBelongsToOtherKnowledgeBase() {
        stubRetrieval(List.of(faqChunk("faq_top", 0.9), faqChunk("faq_low", 0.6)));
        when(faqRepository.findByExternalDocId("faq_top")).thenReturn(Optional.of(faqWithImages("kb-img", null)));

        assertThat(knowledgeBaseService.buildRetrieval(List.of("kb-img"), "公司位置").faqImages()).isEmpty();

        when(faqRepository.findByExternalDocId("faq_top"))
                .thenReturn(Optional.of(faqWithImages("kb-other", "[\"/uploads/knowledge/x.png\"]")));
        lenient().when(faqRepository.findByExternalDocId("faq_low")).thenReturn(Optional.empty());

        assertThat(knowledgeBaseService.buildRetrieval(List.of("kb-img"), "公司位置").faqImages()).isEmpty();
    }

    @Test
    void buildRetrievalSkipsImagesWhenTopFaqIsNotSimilarEnough() {
        // 混合检索对无关问题也会召回 FAQ：向量相似度低于门槛时不带图
        stubRetrieval(List.of(faqChunk("faq_top", 0.33)));
        when(faqRepository.findByExternalDocId("faq_top"))
                .thenReturn(Optional.of(faqWithImages("kb-img", "[\"/uploads/knowledge/a.png\"]")));

        assertThat(knowledgeBaseService.buildRetrieval(List.of("kb-img"), "今天天气怎么样").faqImages()).isEmpty();
    }

    private void stubRetrieval(List<RetrievedChunk> chunks) {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb-img");
        kb.setProvider("SPRING_AI");
        kb.setExternalDatasetId("ds-img");
        kb.setEnabled(true);
        when(knowledgeBaseRepository.findById("kb-img")).thenReturn(Optional.of(kb));
        when(springAiProvider.retrieve(eq("ds-img"), any(RetrievalRequest.class))).thenReturn(chunks);
    }

    private static RetrievedChunk faqChunk(String faqId, double score) {
        return RetrievedChunk.builder()
                .chunkId("c-" + faqId)
                .sourceName("FAQ: " + faqId)
                .content("【业务问题】" + faqId)
                .score(score)
                .vectorScore(score)
                .metadata(Map.of("faqId", faqId))
                .build();
    }

    private static RetrievedChunk docChunk(String documentId, double score) {
        return RetrievedChunk.builder()
                .chunkId("c-" + documentId)
                .documentId(documentId)
                .sourceName("手册")
                .content("文档内容")
                .score(score)
                .metadata(Map.of())
                .build();
    }

    private static KnowledgeFaq faqWithImages(String kbId, String imageUrls) {
        KnowledgeFaq faq = new KnowledgeFaq();
        faq.setKnowledgeBaseId(kbId);
        faq.setImageUrls(imageUrls);
        return faq;
    }

    @Test
    void buildRetrievalContext_dropsSameContentFromSeveralKnowledgeBases() {
        for (String id : List.of("kb-a", "kb-b")) {
            KnowledgeBase kb = new KnowledgeBase();
            kb.setId(id);
            kb.setName(id);
            kb.setEnabled(true);
            kb.setProvider("DIFY");
            kb.setExternalDatasetId("ds-" + id);
            when(knowledgeBaseRepository.findById(id)).thenReturn(Optional.of(kb));
        }
        when(difyProvider.retrieve(eq("ds-kb-a"), any(RetrievalRequest.class))).thenReturn(List.of(
                new com.shimeta.rag.RetrievedChunk("长按电源键 10 秒", "手册A.pdf", 0.8)));
        when(difyProvider.retrieve(eq("ds-kb-b"), any(RetrievalRequest.class))).thenReturn(List.of(
                new com.shimeta.rag.RetrievedChunk("长按电源键  10 秒\n", "手册B.pdf", 0.9),
                new com.shimeta.rag.RetrievedChunk("恢复出厂设置在系统菜单里", "手册B.pdf", 0.5)));

        String context = knowledgeBaseService.buildRetrievalContext(List.of("kb-a", "kb-b"), "怎么重启设备");

        assertThat(context.split("长按电源键", -1)).hasSize(2);
        assertThat(context).contains("手册B.pdf").doesNotContain("手册A.pdf").contains("恢复出厂设置");
    }

    @Test
    void uploadDocuments_rejectsFilesAlreadyInTheKnowledgeBase() throws Exception {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId("kb-dup");
        kb.setName("重复测试库");
        kb.setProvider("DIFY");
        kb.setExternalDatasetId("ds-dup");
        when(knowledgeBaseRepository.findById("kb-dup")).thenReturn(Optional.of(kb));
        when(resourceAuthorizationService.canManageKnowledgeBase(any(), eq(kb))).thenReturn(true);
        byte[] bytes = "# 手册内容".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        KnowledgeDocument existing = new KnowledgeDocument();
        existing.setName("手册.md");
        existing.setSha256(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
        when(documentRepository.findByKnowledgeBaseId("kb-dup")).thenReturn(List.of(existing));

        MockMultipartFile renamed = new MockMultipartFile("files", "手册-副本.md", "text/markdown", bytes);
        assertThatThrownBy(() -> knowledgeBaseService.uploadDocuments("kb-dup", List.of(renamed)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("「手册-副本.md」和已有的「手册.md」内容完全相同");

        when(documentRepository.findByKnowledgeBaseId("kb-dup")).thenReturn(List.of());
        MockMultipartFile a = new MockMultipartFile("files", "a.md", "text/markdown", "同一内容".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        MockMultipartFile b = new MockMultipartFile("files", "b.md", "text/markdown", "同一内容".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThatThrownBy(() -> knowledgeBaseService.uploadDocuments("kb-dup", List.of(a, b)))
                .hasMessageContaining("「b.md」和同一批的「a.md」内容完全相同");
        verify(difyProvider, org.mockito.Mockito.never()).uploadDocument(anyString(), any());
    }
}
