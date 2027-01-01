package com.shimeta.rag;

import com.shimeta.model.EmbeddingConfig;
import com.shimeta.model.KnowledgeBase;
import com.shimeta.model.KnowledgeDocumentChunk;
import com.shimeta.model.KnowledgeGraphTriplet;
import com.shimeta.model.RerankConfig;
import com.shimeta.rag.cache.SemanticCacheService;
import com.shimeta.rag.dto.DifyDatasetDto;
import com.shimeta.rag.dto.DifyDocumentDto;
import com.shimeta.rag.dto.KnowledgeCostStatsDto;
import com.shimeta.service.RerankConfigService;
import com.shimeta.rag.engine.RetrievalRequest;
import com.shimeta.rag.graph.GraphRagService;
import com.shimeta.rag.pipeline.Bm25KeywordIndex;
import com.shimeta.rag.pipeline.ContextBudgetPruner;
import com.shimeta.rag.pipeline.ChunkSettings;
import com.shimeta.rag.pipeline.DocumentChunker;
import com.shimeta.rag.pipeline.KeywordRetriever;
import com.shimeta.rag.pipeline.LocalEmbeddingService;
import com.shimeta.rag.pipeline.PgChunkSearch;
import com.shimeta.rag.pipeline.QueryTransformer;
import com.shimeta.rag.pipeline.RrfFusion;
import com.shimeta.trace.ChatTraceContext;
import com.shimeta.rag.parser.DocumentParsingService;
import com.shimeta.repository.KnowledgeBaseRepository;
import com.shimeta.repository.KnowledgeDocumentChunkRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Spring AI 原生自研 RAG 引擎 Provider 实现
 * P1 基线：全自主可控的本地切片、向量化（维度跟随激活的 Embedding 模型）与双路混合检索
 * P2 增强：高级父子分块 (Parent-Child Chunking)、Query 智能改写与 Token 预算裁剪
 * P3 治理：多格式深度解析 (CSV表头携带/DOCX/PDF流式/OCR识别) 与成本可观测性
 * P4 差异化：语义缓存 (<5ms 响应与 100% Token 节省)、图文跨模态多模态检索 (Chapter 18) 与 GraphRAG 实体多跳试点
 */
@Service
public class SpringAiKnowledgeBaseProvider implements KnowledgeBaseProvider {

    private static final Logger log = LoggerFactory.getLogger(SpringAiKnowledgeBaseProvider.class);
    private static final String RERANK_MODE_MODEL = "reranking_model";
    private static final int RERANK_MIN_CANDIDATES = 20;
    private static final int RERANK_MAX_CANDIDATES = 100;
    private static final int RERANK_MAX_DOCUMENT_CHARS = 4000;
    private static final double KEYWORD_ROUTE_MIN_SCORE = 0.2;

    private final KnowledgeDocumentChunkRepository chunkRepository;
    private final KnowledgeBaseRepository knowledgeBaseRepository;
    private final DocumentChunker documentChunker;
    private final LocalEmbeddingService embeddingService;
    private final KeywordRetriever keywordRetriever;
    private final QueryTransformer queryTransformer;
    private final ContextBudgetPruner budgetPruner;
    private final DocumentParsingService documentParsingService;
    private final SemanticCacheService semanticCacheService;
    private final GraphRagService graphRagService;
    private final PgChunkSearch pgChunkSearch;
    private final RerankConfigService rerankConfigService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private Bm25KeywordIndex bm25Index;

    /** BM25 关键词索引；没有注入时（部分单元测试）沿用数据库的关键词匹配 */
    @Autowired(required = false)
    public void setBm25Index(Bm25KeywordIndex bm25Index) {
        this.bm25Index = bm25Index;
    }

    private org.springframework.context.ApplicationEventPublisher eventPublisher;
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    public void setEventPublisher(org.springframework.context.ApplicationEventPublisher eventPublisher) {
        this.eventPublisher = eventPublisher;
    }

    @Autowired(required = false)
    public void setTransactionManager(org.springframework.transaction.PlatformTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    /** 文档的切片重建了（补充索引项要按内容重新挂到新分块上） */
    public record DocumentChunksRebuiltEvent(String knowledgeBaseId, String documentId, List<KnowledgeDocumentChunk> chunks) {
    }

    /** 文档删除了（补充索引候选一并清掉） */
    public record DocumentRemovedEvent(String knowledgeBaseId, String documentId) {
    }

    private void publish(Object event) {
        if (eventPublisher != null) {
            eventPublisher.publishEvent(event);
        }
    }

    /**
     * 补充索引项（v2.1.0 C）：把一个「顾客可能怎么问」存成只用于召回的切片。向量和 BM25 用问题文字，
     * 命中后交给模型的是原分块内容（父块或分块本身），问题文字不进入模型上下文。
     */
    @Transactional
    public String createIndexChunk(KnowledgeDocumentChunk source, String question) {
        KnowledgeDocumentChunk c = new KnowledgeDocumentChunk();
        c.setKnowledgeBaseId(source.getKnowledgeBaseId());
        c.setDocumentId(null);
        c.setIndexDocumentId(source.getDocumentId());
        c.setIndexSourceId(source.getId());
        c.setChunkType(KnowledgeDocumentChunk.TYPE_INDEX);
        c.setChunkIndex(source.getChunkIndex());
        c.setContent(question);
        String parent = source.getParentContent() != null && !source.getParentContent().isBlank()
                ? source.getParentContent() : source.getContent();
        c.setParentContent(parent);
        c.setParentChunkId(source.getParentChunkId());
        c.setContextTitle(source.getContextTitle());
        c.setMetadataJson(source.getMetadataJson());
        c.setCharacterCount(question.length());
        c.setTokenCount(documentChunker.estimateTokens(question));
        c.setEnabled(!Boolean.FALSE.equals(source.getEnabled()));
        applyEmbedding(c, embeddingService.embed(question));
        c = chunkRepository.save(c);
        if (semanticCacheService != null) {
            semanticCacheService.clearCache(source.getKnowledgeBaseId());
        }
        return c.getId();
    }

    @Transactional
    public void deleteIndexChunk(String chunkId) {
        if (chunkId == null) {
            return;
        }
        chunkRepository.findById(chunkId).filter(KnowledgeDocumentChunk::indexItem).ifPresent(c -> {
            chunkRepository.delete(c);
            if (semanticCacheService != null) {
                semanticCacheService.clearCache(c.getKnowledgeBaseId());
            }
        });
    }

    /**
     * 图文知识库 M2：给一张图建派生切片（chunkType = FIGURE，内容是图中原样文字，可以交给模型），
     * 有描述时再建一条指向它的索引项（只用于召回，命中后换成派生切片的内容，描述不交给模型）。
     * 先删掉这张图原来的派生切片，重复执行不会重复入库。
     *
     * @param content     派生切片内容；为空时不建任何切片（只删除）
     * @param description 图片描述；为空时不建索引项
     */
    @Transactional
    public void replaceFigureChunks(String kbId, String chunkDocumentId, String figureId, String sourceName,
                                    String contextTitle, Integer pageNumber, String content, String description,
                                    boolean enabled) {
        chunkRepository.deleteByFigureIdIn(List.of(figureId));
        if (content != null && !content.isBlank()) {
            KnowledgeDocumentChunk c = new KnowledgeDocumentChunk();
            c.setKnowledgeBaseId(kbId);
            c.setDocumentId(null);
            c.setIndexDocumentId(chunkDocumentId);
            c.setFigureId(figureId);
            c.setChunkType(KnowledgeDocumentChunk.TYPE_FIGURE);
            c.setChunkIndex(pageNumber == null ? 0 : Math.max(0, pageNumber - 1));
            c.setContent(content);
            c.setContextTitle(contextTitle);
            c.setCharacterCount(content.length());
            c.setTokenCount(documentChunker.estimateTokens(content));
            c.setEnabled(enabled);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("sourceName", sourceName);
            meta.put("figureId", figureId);
            meta.put("chunkType", KnowledgeDocumentChunk.TYPE_FIGURE);
            if (pageNumber != null) {
                meta.put("pageNumber", pageNumber);
            }
            try {
                c.setMetadataJson(objectMapper.writeValueAsString(meta));
            } catch (Exception e) {
                c.setMetadataJson("{}");
            }
            applyEmbedding(c, embeddingService.embed(DocumentChunker.indexText(contextTitle, content)));
            c = chunkRepository.save(c);
            if (description != null && !description.isBlank()) {
                KnowledgeDocumentChunk idx = new KnowledgeDocumentChunk();
                idx.setKnowledgeBaseId(kbId);
                idx.setDocumentId(null);
                idx.setIndexDocumentId(chunkDocumentId);
                idx.setIndexSourceId(c.getId());
                idx.setFigureId(figureId);
                idx.setChunkType(KnowledgeDocumentChunk.TYPE_INDEX);
                idx.setChunkIndex(c.getChunkIndex());
                idx.setContent(description);
                idx.setParentContent(content);
                idx.setContextTitle(contextTitle);
                idx.setMetadataJson(c.getMetadataJson());
                idx.setCharacterCount(description.length());
                idx.setTokenCount(documentChunker.estimateTokens(description));
                idx.setEnabled(enabled);
                applyEmbedding(idx, embeddingService.embed(DocumentChunker.indexText(contextTitle, description)));
                chunkRepository.save(idx);
            }
        }
        if (semanticCacheService != null) {
            semanticCacheService.clearCache(kbId);
        }
    }

    /** 删除一批图的派生切片和描述索引项 */
    @Transactional
    public int deleteFigureChunks(String kbId, java.util.Collection<String> figureIds) {
        if (figureIds == null || figureIds.isEmpty()) {
            return 0;
        }
        int n = chunkRepository.deleteByFigureIdIn(figureIds);
        if (n > 0 && semanticCacheService != null) {
            semanticCacheService.clearCache(kbId);
        }
        return n;
    }

    @Autowired
    public SpringAiKnowledgeBaseProvider(KnowledgeDocumentChunkRepository chunkRepository,
                                         KnowledgeBaseRepository knowledgeBaseRepository,
                                         DocumentChunker documentChunker,
                                         LocalEmbeddingService embeddingService,
                                         KeywordRetriever keywordRetriever,
                                         QueryTransformer queryTransformer,
                                         ContextBudgetPruner budgetPruner,
                                         @Autowired(required = false) DocumentParsingService documentParsingService,
                                         @Autowired(required = false) SemanticCacheService semanticCacheService,
                                         @Autowired(required = false) GraphRagService graphRagService,
                                         @Autowired(required = false) PgChunkSearch pgChunkSearch,
                                         @Autowired(required = false) RerankConfigService rerankConfigService) {
        this.chunkRepository = chunkRepository;
        this.knowledgeBaseRepository = knowledgeBaseRepository;
        this.documentChunker = documentChunker;
        this.embeddingService = embeddingService;
        this.keywordRetriever = keywordRetriever;
        this.queryTransformer = queryTransformer;
        this.budgetPruner = budgetPruner;
        this.documentParsingService = documentParsingService != null ? documentParsingService : new DocumentParsingService(null);
        this.semanticCacheService = semanticCacheService;
        this.graphRagService = graphRagService;
        this.pgChunkSearch = pgChunkSearch;
        this.rerankConfigService = rerankConfigService;
    }

    public SpringAiKnowledgeBaseProvider(KnowledgeDocumentChunkRepository chunkRepository,
                                         KnowledgeBaseRepository knowledgeBaseRepository,
                                         DocumentChunker documentChunker,
                                         LocalEmbeddingService embeddingService,
                                         KeywordRetriever keywordRetriever,
                                         QueryTransformer queryTransformer,
                                         ContextBudgetPruner budgetPruner,
                                         DocumentParsingService documentParsingService) {
        this(chunkRepository, knowledgeBaseRepository, documentChunker, embeddingService, keywordRetriever, queryTransformer, budgetPruner, documentParsingService, null, null, null, null);
    }

    public SpringAiKnowledgeBaseProvider(KnowledgeDocumentChunkRepository chunkRepository,
                                         KnowledgeBaseRepository knowledgeBaseRepository,
                                         DocumentChunker documentChunker,
                                         LocalEmbeddingService embeddingService,
                                         KeywordRetriever keywordRetriever,
                                         QueryTransformer queryTransformer,
                                         ContextBudgetPruner budgetPruner) {
        this(chunkRepository, knowledgeBaseRepository, documentChunker, embeddingService, keywordRetriever, queryTransformer, budgetPruner, null, null, null, null, null);
    }

    @Override
    public String getProviderType() {
        return "SPRING_AI";
    }

    @Override
    public String getBaseUrl() {
        return "local://spring-ai-rag-engine";
    }

    @Override
    public DifyDatasetDto createDataset(String name, String description, String indexingTechnique, String permission,
                                         String embeddingModel, String embeddingProvider, String searchMethod,
                                         Integer topK, Boolean rerankEnabled, String rerankMode, String rerankModel,
                                         String rerankModelProvider, Double vectorWeight, Double keywordWeight) {
        String handleId = "spring_ai_kb_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        DifyDatasetDto dto = new DifyDatasetDto();
        dto.setId(handleId);
        dto.setName(name);
        dto.setDescription(description);
        dto.setIndexingTechnique(indexingTechnique != null ? indexingTechnique : "high_quality");
        dto.setPermission(permission != null ? permission : "only_me");
        dto.setEmbeddingModel(embeddingModel != null ? embeddingModel : "text-embedding-v3");
        dto.setEmbeddingModelProvider(embeddingProvider != null ? embeddingProvider : "spring_ai");
        dto.setDocumentCount(0);
        dto.setWordCount(0L);
        log.info("初始化 Spring AI 自研物理知识库数据集: handleId={}, name={}", handleId, name);
        return dto;
    }

    @Override
    public void updateDataset(String externalDatasetId, String name, String description, String searchMethod,
                              Integer topK, Boolean rerankEnabled, String rerankMode, String rerankModel,
                              String rerankModelProvider, Double vectorWeight, Double keywordWeight) {
        log.info("更新 Spring AI 自研知识库配置: handleId={}, name={}, searchMethod={}", externalDatasetId, name, searchMethod);
    }

    @Override
    public List<DifyDatasetDto> listExternalDatasets() {
        return Collections.emptyList();
    }

    @Override
    @Transactional
    public void deleteDataset(String externalDatasetId) {
        log.info("删除 Spring AI 自研物理知识库数据集切片: externalDatasetId={}", externalDatasetId);
        String kbId = resolveKnowledgeBaseId(externalDatasetId);
        if (kbId != null) {
            chunkRepository.deleteByKnowledgeBaseId(kbId);
            if (semanticCacheService != null) {
                semanticCacheService.clearCache(kbId);
            }
            if (graphRagService != null) {
                graphRagService.deleteByKnowledgeBaseId(kbId);
            }
        }
    }

    @Override
    @Transactional
    public DifyDocumentDto uploadDocument(String externalDatasetId, MultipartFile file) {
        return uploadDocument(externalDatasetId, file, "high_quality", "automatic", "text_model", "upload");
    }

    @Transactional
    public DifyDocumentDto uploadDocument(String externalDatasetId, MultipartFile file, String indexingTechnique,
                                          String processType, String docForm, String docType) {
        return uploadDocument(externalDatasetId, file, (ChunkSettings) null);
    }

    /** @param chunkSettings 分块设置，null 表示默认 */
    @Transactional
    public DifyDocumentDto uploadDocument(String externalDatasetId, MultipartFile file, ChunkSettings chunkSettings) {
        String kbId = resolveKnowledgeBaseId(externalDatasetId);
        if (kbId == null) {
            kbId = externalDatasetId;
        }

        String fileName = (file != null && file.getOriginalFilename() != null)
                ? file.getOriginalFilename()
                : "document_" + UUID.randomUUID().toString().substring(0, 8);

        byte[] fileBytes;
        try {
            fileBytes = (file != null) ? file.getBytes() : new byte[0];
        } catch (Exception e) {
            log.warn("读取上传文件字节流失败: {}", e.getMessage());
            fileBytes = new byte[0];
        }

        DocumentParsingService.ParseResult parseResult = documentParsingService.parse(fileBytes, fileName,
                chunkSettings != null && chunkSettings.pdfOcr());
        String textContent = parseResult.text();
        if (textContent == null || textContent.isBlank()) {
            textContent = extractText(file);
        }

        long totalTokens = documentChunker.estimateTokens(textContent);
        String docId = UUID.randomUUID().toString();
        List<KnowledgeDocumentChunk> entities = buildChunks(kbId, docId, fileName, parseResult, textContent, null, chunkSettings);

        chunkRepository.saveAll(entities);
        log.info("Spring AI 自研多格式智能解析与向量入库完成: kbId={}, docId={}, fileName={}, format={}, parser={}, chunkCount={}, tokens={}",
                kbId, docId, fileName, parseResult.format(), parseResult.parserType(), entities.size(), totalTokens);

        afterChunksSaved(kbId, entities);

        // 累加知识库成本 Embedding Tokens 与估算金额
        try {
            Optional<KnowledgeBase> kbOpt = knowledgeBaseRepository.findById(kbId);
            if (kbOpt.isPresent()) {
                KnowledgeBase kb = kbOpt.get();
                long curEmbedTokens = kb.getEmbeddingTokens() != null ? kb.getEmbeddingTokens() : 0L;
                kb.setEmbeddingTokens(curEmbedTokens + totalTokens);
                kb.setEstimatedCost(KnowledgeCostStatsDto.estimateCost(kb.getEmbeddingTokens(), kb.getRerankTokens()));
                knowledgeBaseRepository.save(kb);
            }
        } catch (Exception e) {
            log.warn("更新知识库 Embedding Tokens 成本统计失败: {}", e.getMessage());
        }
        return uploadedDocumentDto(docId, fileName, textContent, totalTokens);
    }

    /**
     * 用保存的原件重新解析、切片、向量化一个文档，替换它原来的切片（文档 ID 不变）。
     * 用于解析或切片方式升级后（例如加上下文标题）让已有文档生效
     *
     * @return 新的切片数
     */
    @Transactional
    public int rebuildDocument(String externalDatasetId, String docId, String fileName, byte[] fileBytes,
                               EmbeddingConfig embeddingConfig) {
        return rebuildDocument(externalDatasetId, docId, fileName, fileBytes, embeddingConfig, null);
    }

    /** @param chunkSettings 文档保存的分块设置，null 表示默认 */
    @Transactional
    public int rebuildDocument(String externalDatasetId, String docId, String fileName, byte[] fileBytes,
                               EmbeddingConfig embeddingConfig, ChunkSettings chunkSettings) {
        if (com.shimeta.model.KnowledgeFigure.isImageItemDoc(docId)) {
            // 图片库的图没有正文切片，检索内容是图片的说明和识别结果（由图片库自己重建）
            throw new IllegalArgumentException("图片库里的图片不能按文档重新解析");
        }
        String kbId = resolveKnowledgeBaseId(externalDatasetId);
        if (kbId == null) {
            kbId = externalDatasetId;
        }
        DocumentParsingService.ParseResult parseResult = documentParsingService.parse(fileBytes, fileName,
                chunkSettings != null && chunkSettings.pdfOcr());
        String textContent = parseResult.text();
        if (textContent == null || textContent.isBlank()) {
            throw new IllegalStateException("文件解析后没有文字");
        }
        List<KnowledgeDocumentChunk> entities = buildChunks(kbId, docId, fileName, parseResult, textContent, embeddingConfig, chunkSettings);
        chunkRepository.deleteByDocumentId(docId);
        chunkRepository.deleteByIndexDocumentId(docId);
        chunkRepository.flush();
        chunkRepository.saveAll(entities);
        log.info("重建文档切片: kbId={}, docId={}, fileName={}, chunkCount={}", kbId, docId, fileName, entities.size());
        afterChunksSaved(kbId, entities);
        publish(new DocumentChunksRebuiltEvent(kbId, docId, entities));
        return entities.size();
    }

    private void afterChunksSaved(String kbId, List<KnowledgeDocumentChunk> entities) {
        // P4: 触发 GraphRAG 实体三元组智能提取 (实体抽取与关联建模)
        if (graphRagService != null) {
            try {
                for (KnowledgeDocumentChunk ch : entities) {
                    graphRagService.extractAndSaveTriplets(kbId, ch.getId(), ch.getContent());
                }
            } catch (Exception e) {
                log.warn("GraphRAG 实体三元组提取异常: {}", e.getMessage());
            }
        }

        // P4: 文档变更自动使语义缓存失效
        if (semanticCacheService != null) {
            semanticCacheService.clearCache(kbId);
        }
    }

    /** 切片结果预览：只解析和切片，不向量化、不入库 */
    public record ChunkPreview(DocumentChunker.ParentChildPiece piece, String contextTitle) {}

    public record PreviewResult(String format, String parserType, boolean scanned, int textChars,
                                List<ChunkPreview> chunks) {}

    public PreviewResult previewChunks(byte[] fileBytes, String fileName, ChunkSettings chunkSettings) {
        DocumentParsingService.ParseResult parseResult = documentParsingService.parse(fileBytes, fileName,
                chunkSettings != null && chunkSettings.pdfOcr());
        String textContent = parseResult.text();
        if (textContent == null || textContent.isBlank()) {
            throw new IllegalArgumentException("文件解析后没有文字，无法预览分块");
        }
        List<DocumentChunker.ParentChildPiece> pieces = splitPieces(textContent, chunkSettings);
        boolean isDocImage = Boolean.TRUE.equals(parseResult.metadata().get("isImage"));
        List<String> titles = isDocImage ? null
                : documentChunker.contextTitles(textContent, pieces, DocumentChunker.documentTitle(fileName));
        List<ChunkPreview> out = new ArrayList<>();
        for (int i = 0; i < pieces.size(); i++) {
            out.add(new ChunkPreview(pieces.get(i), titles == null ? null : titles.get(i)));
        }
        return new PreviewResult(parseResult.format(), parseResult.parserType(), parseResult.isScanned(),
                textContent.length(), out);
    }

    private List<DocumentChunker.ParentChildPiece> splitPieces(String textContent, ChunkSettings chunkSettings) {
        List<DocumentChunker.ParentChildPiece> pieces = documentChunker.split(textContent, chunkSettings);
        if (pieces.isEmpty() && !textContent.isBlank()) {
            pieces = List.of(new DocumentChunker.ParentChildPiece(0, textContent, null, textContent, textContent.length(),
                    documentChunker.estimateTokens(textContent), "STANDALONE"));
        }
        return pieces;
    }

    /** 文档异步建索引的阶段进度回调 */
    @FunctionalInterface
    public interface IndexProgressListener {
        void onStage(String stage, int done, int total);
    }

    /** 异步建索引完成后的文档摘要 */
    public record IndexedDocumentResult(
            String externalDocId,
            String fileName,
            long wordCount,
            long tokenCount,
            int chunkCount,
            String fileFormat,
            String parserType,
            boolean scanned
    ) {}

    /**
     * 按原始字节流执行「解析 → 切片 → 逐块向量化 → 写入切片」，并实时回调各阶段进度。
     * 不在整个向量化循环上开启长事务，避免大文档长时间占用数据库连接；仅在最终写入切片阶段短事务落库。
     */
    public IndexedDocumentResult indexDocumentBytes(String externalDatasetId, String docId, String fileName,
                                                    byte[] fileBytes, ChunkSettings chunkSettings,
                                                    IndexProgressListener listener,
                                                    BooleanSupplier cancelledCheck) {
        String kbId = resolveKnowledgeBaseId(externalDatasetId);
        if (kbId == null) {
            kbId = externalDatasetId;
        }
        String safeName = (fileName != null && !fileName.isBlank())
                ? fileName
                : "document_" + UUID.randomUUID().toString().substring(0, 8);
        byte[] safeBytes = fileBytes != null ? fileBytes : new byte[0];
        boolean pdfOcr = chunkSettings != null && chunkSettings.pdfOcr();

        checkNotCancelled(cancelledCheck);
        notifyStage(listener, pdfOcr ? "OCR" : "PARSING", 0, 0);

        DocumentParsingService.ParseResult parseResult = documentParsingService.parse(
                safeBytes, safeName, pdfOcr,
                (donePages, totalPages) -> {
                    checkNotCancelled(cancelledCheck);
                    notifyStage(listener, "OCR", donePages, totalPages);
                });

        checkNotCancelled(cancelledCheck);
        String textContent = parseResult.text();
        if (textContent == null || textContent.isBlank()) {
            textContent = safeBytes.length > 0 ? new String(safeBytes, StandardCharsets.UTF_8) : "";
        }

        long totalTokens = documentChunker.estimateTokens(textContent);
        notifyStage(listener, "CHUNKING", 0, 0);

        List<KnowledgeDocumentChunk> entities = buildChunks(
                kbId, docId, safeName, parseResult, textContent, null, chunkSettings, listener, cancelledCheck);

        checkNotCancelled(cancelledCheck);
        notifyStage(listener, "SAVING", entities.size(), entities.size());

        saveChunksAndPostProcess(kbId, docId, entities);

        log.info("Spring AI 异步解析与向量入库完成: kbId={}, docId={}, fileName={}, format={}, parser={}, chunkCount={}, tokens={}",
                kbId, docId, safeName, parseResult.format(), parseResult.parserType(), entities.size(), totalTokens);

        return new IndexedDocumentResult(
                docId,
                safeName,
                textContent.length(),
                totalTokens,
                entities.size(),
                parseResult.format(),
                parseResult.parserType(),
                parseResult.isScanned()
        );
    }

    @Transactional
    public void saveChunksAndPostProcess(String kbId, String docId, List<KnowledgeDocumentChunk> entities) {
        Runnable saveAction = () -> {
            chunkRepository.deleteByDocumentId(docId);
            chunkRepository.deleteByIndexDocumentId(docId);
            chunkRepository.saveAll(entities);
            afterChunksSaved(kbId, entities);
        };
        if (transactionManager != null) {
            new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> saveAction.run());
        } else {
            saveAction.run();
        }
    }

    private static void notifyStage(IndexProgressListener listener, String stage, int done, int total) {
        if (listener != null) {
            listener.onStage(stage, done, total);
        }
    }

    private static void checkNotCancelled(BooleanSupplier cancelledCheck) {
        if ((cancelledCheck != null && cancelledCheck.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("文档索引任务已取消");
        }
    }

    /** 解析结果切片、加上下文标题、向量化，返回待保存的切片（不保存） */
    private List<KnowledgeDocumentChunk> buildChunks(String kbId, String docId, String fileName,
                                                     DocumentParsingService.ParseResult parseResult, String textContent,
                                                     EmbeddingConfig embeddingConfig, ChunkSettings chunkSettings) {
        return buildChunks(kbId, docId, fileName, parseResult, textContent, embeddingConfig, chunkSettings, null, null);
    }

    private List<KnowledgeDocumentChunk> buildChunks(String kbId, String docId, String fileName,
                                                     DocumentParsingService.ParseResult parseResult, String textContent,
                                                     EmbeddingConfig embeddingConfig, ChunkSettings chunkSettings,
                                                     IndexProgressListener listener, BooleanSupplier cancelledCheck) {
        // P2: 高级父子切片管线 (Parent-Child Chunking)；分块大小按文档的分块设置
        List<DocumentChunker.ParentChildPiece> pieces = splitPieces(textContent, chunkSettings);
        // 3.2：每个切片带上「文档名 › 章 › 节」，向量化和关键词检索用标题 + 正文
        List<String> titles = documentChunker.contextTitles(textContent, pieces, DocumentChunker.documentTitle(fileName));

        boolean isDocImage = Boolean.TRUE.equals(parseResult.metadata().get("isImage"));
        String docImageUrl = (parseResult.metadata().get("imageUrl") != null) ? String.valueOf(parseResult.metadata().get("imageUrl")) : null;
        String docImageCaption = (parseResult.metadata().get("imageCaption") != null) ? String.valueOf(parseResult.metadata().get("imageCaption")) : null;

        List<KnowledgeDocumentChunk> entities = new ArrayList<>();
        int totalPieces = pieces.size();
        notifyStage(listener, "EMBEDDING", 0, totalPieces);

        for (int pieceNo = 0; pieceNo < totalPieces; pieceNo++) {
            checkNotCancelled(cancelledCheck);
            DocumentChunker.ParentChildPiece piece = pieces.get(pieceNo);
            String contextTitle = isDocImage ? null : titles.get(pieceNo);
            KnowledgeDocumentChunk chunk = new KnowledgeDocumentChunk();
            chunk.setKnowledgeBaseId(kbId);
            chunk.setDocumentId(docId);
            chunk.setChunkIndex(piece.index());
            chunk.setContent(piece.childContent());
            chunk.setParentChunkId(piece.parentChunkId());
            chunk.setParentContent(piece.parentContent());
            chunk.setChunkType(isDocImage ? "IMAGE" : piece.chunkType());
            chunk.setCharacterCount(piece.charCount());
            chunk.setTokenCount(piece.tokenCount());
            chunk.setEnabled(true);

            // P4 多模态属性装配 (Chapter 18)
            if (isDocImage) {
                chunk.setImageUrl(docImageUrl);
                chunk.setImageCaption(docImageCaption != null ? docImageCaption : piece.childContent());
                chunk.setMatchedBy("TEXT_ONLY");
                float[] vector = embeddingConfig == null
                        ? embeddingService.embedImage(docImageUrl, chunk.getImageCaption())
                        : embeddingService.embedImage(docImageUrl, chunk.getImageCaption(), embeddingConfig);
                applyEmbedding(chunk, vector);
            } else {
                chunk.setContextTitle(contextTitle);
                String indexText = DocumentChunker.indexText(contextTitle, piece.childContent());
                float[] vector = embeddingConfig == null
                        ? embeddingService.embed(indexText)
                        : embeddingService.embed(indexText, embeddingConfig);
                applyEmbedding(chunk, vector);
            }

            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("sourceName", fileName);
            if (contextTitle != null) {
                meta.put("contextTitle", contextTitle);
            }
            meta.put("chunkIndex", piece.index());
            meta.put("charCount", piece.charCount());
            meta.put("chunkType", chunk.getChunkType());
            meta.put("fileFormat", parseResult.format());
            meta.put("parserType", parseResult.parserType());
            meta.put("isScanned", parseResult.isScanned());
            if (piece.parentChunkId() != null) {
                meta.put("parentChunkId", piece.parentChunkId());
            }
            if (isDocImage) {
                meta.put("isImage", true);
                meta.put("imageUrl", docImageUrl);
                meta.put("imageCaption", docImageCaption);
            }
            try {
                chunk.setMetadataJson(objectMapper.writeValueAsString(meta));
            } catch (Exception e) {
                chunk.setMetadataJson("{}");
            }

            entities.add(chunk);
            notifyStage(listener, "EMBEDDING", pieceNo + 1, totalPieces);
        }
        return entities;
    }

    private static DifyDocumentDto uploadedDocumentDto(String docId, String fileName, String textContent, long totalTokens) {
        DifyDocumentDto dto = new DifyDocumentDto();
        dto.setId(docId);
        dto.setName(fileName);
        dto.setWordCount((long) textContent.length());
        dto.setTokens(totalTokens);
        dto.setIndexingStatus("completed");
        return dto;
    }

    @Override
    @Transactional
    public void deleteDocument(String externalDatasetId, String externalDocId) {
        if (externalDocId != null && !externalDocId.isBlank()) {
            chunkRepository.deleteByDocumentId(externalDocId);
            chunkRepository.deleteByIndexDocumentId(externalDocId);
            String kbId = resolveKnowledgeBaseId(externalDatasetId);
            publish(new DocumentRemovedEvent(kbId, externalDocId));
            if (kbId != null && semanticCacheService != null) {
                semanticCacheService.clearCache(kbId);
            }
            log.info("删除自研文档切片: docId={}", externalDocId);
        }
    }

    @Override
    public List<DifyDocumentDto> listDocuments(String externalDatasetId, int page, int limit) {
        return Collections.emptyList();
    }

    @Override
    @Transactional
    public DifyDocumentDto syncFaqDocument(String externalDatasetId, String existingExternalDocId, String question,
                                          String answer, String category) {
        return syncFaqDocument(externalDatasetId, existingExternalDocId, question, answer, category, true, null);
    }

    @Transactional
    public DifyDocumentDto syncFaqDocument(String externalDatasetId, String existingExternalDocId, String question,
                                          String answer, String category, boolean enabled, EmbeddingConfig embeddingConfig) {
        return syncFaqDocument(externalDatasetId, existingExternalDocId, question, answer, category, enabled,
                embeddingConfig, List.of());
    }

    /**
     * FAQ 切片：检索用的正文（向量和 BM25）带上已生效的相似问法，命中后交给模型的父块只有「标准问 + 答案」，
     * 别名文本不单独进入模型上下文。
     */
    @Transactional
    public DifyDocumentDto syncFaqDocument(String externalDatasetId, String existingExternalDocId, String question,
                                          String answer, String category, boolean enabled, EmbeddingConfig embeddingConfig,
                                          List<String> aliases) {
        String kbId = resolveKnowledgeBaseId(externalDatasetId);
        if (kbId == null) {
            kbId = externalDatasetId;
        }

        String faqDocId = (existingExternalDocId != null && !existingExternalDocId.isBlank())
                ? existingExternalDocId
                : "faq_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        // 先清理可能存在的旧分段
        chunkRepository.deleteByFaqId(faqDocId);

        String combinedText = "【业务问题】" + question + "\n【标准解答】" + answer;
        List<String> similar = aliases == null ? List.of()
                : aliases.stream().filter(a -> a != null && !a.isBlank()).map(String::strip).toList();
        String indexText = similar.isEmpty() ? combinedText
                : "【业务问题】" + question + "\n【相似问法】" + String.join("；", similar) + "\n【标准解答】" + answer;
        long tokens = documentChunker.estimateTokens(indexText);

        KnowledgeDocumentChunk chunk = new KnowledgeDocumentChunk();
        chunk.setKnowledgeBaseId(kbId);
        chunk.setFaqId(faqDocId);
        chunk.setChunkIndex(0);
        chunk.setContent(indexText);
        chunk.setParentContent(combinedText);
        chunk.setChunkType("STANDALONE");
        chunk.setCharacterCount(indexText.length());
        chunk.setTokenCount(tokens);
        chunk.setEnabled(enabled);

        float[] vector = embeddingConfig == null
                ? embeddingService.embed(indexText)
                : embeddingService.embed(indexText, embeddingConfig);
        applyEmbedding(chunk, vector);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("sourceName", "FAQ: " + question);
        meta.put("category", category != null ? category : "通用问答");
        meta.put("docType", "faq");
        try {
            chunk.setMetadataJson(objectMapper.writeValueAsString(meta));
        } catch (Exception ignored) {}

        chunkRepository.save(chunk);

        // P4: FAQ 录入抽取 GraphRAG 三元组并清除缓存
        if (graphRagService != null) {
            try {
                graphRagService.extractAndSaveTriplets(kbId, chunk.getId(), combinedText);
            } catch (Exception ignored) {}
        }
        if (semanticCacheService != null) {
            semanticCacheService.clearCache(kbId);
        }

        DifyDocumentDto dto = new DifyDocumentDto();
        dto.setId(faqDocId);
        dto.setName(question);
        dto.setWordCount((long) combinedText.length());
        dto.setTokens(tokens);
        dto.setIndexingStatus("completed");
        return dto;
    }

    @Override
    @Transactional
    public void deleteFaqDocument(String externalDatasetId, String externalDocId) {
        if (externalDocId != null && !externalDocId.isBlank()) {
            chunkRepository.deleteByFaqId(externalDocId);
            String kbId = resolveKnowledgeBaseId(externalDatasetId);
            if (kbId != null && semanticCacheService != null) {
                semanticCacheService.clearCache(kbId);
            }
            log.info("删除自研 FAQ 切片: faqId={}", externalDocId);
        }
    }

    @Override
    public List<RetrievedChunk> retrieve(String externalDatasetId, String query) {
        return retrieve(externalDatasetId, query, 3, 0.3);
    }

    @Override
    public List<RetrievedChunk> retrieve(String externalDatasetId, String query, Integer topK, Double scoreThreshold) {
        RetrievalRequest req = RetrievalRequest.builder()
                .knowledgeBaseId(externalDatasetId)
                .query(query)
                .topK(topK != null ? topK : 3)
                .scoreThreshold(scoreThreshold != null ? scoreThreshold : 0.3)
                .searchMethod("hybrid_search")
                .rerankEnabled(false)
                .vectorWeight(0.5)
                .keywordWeight(0.5)
                .rewriteEnabled(false)
                .expandParent(true)
                .maxContextTokens(ContextBudgetPruner.DEFAULT_MAX_CONTEXT_TOKENS)
                .cacheEnabled(true)
                .build();
        return retrieve(externalDatasetId, req);
    }

    @Override
    public List<RetrievedChunk> retrieve(String externalDatasetId, RetrievalRequest request) {
        if (request == null || request.query() == null || request.query().isBlank()) {
            return Collections.emptyList();
        }

        String kbId = resolveKnowledgeBaseId(externalDatasetId);
        if (kbId == null) {
            kbId = externalDatasetId;
        }

        long retrievalStart = System.currentTimeMillis();
        ChatTraceContext traceCtx = ChatTraceContext.current();

        // 1. P4 语义缓存检查 (Semantic Cache Check): 相似度 >= 0.95 判定为同一语义，直接瞬时返回
        boolean cacheEnabled = request.cacheEnabled() == null || Boolean.TRUE.equals(request.cacheEnabled());
        if (cacheEnabled && semanticCacheService != null) {
            try {
                Optional<SemanticCacheService.CacheLookupResult> cacheHit = semanticCacheService.lookup(kbId, request.query(), null, 0.95);
                if (cacheHit.isPresent()) {
                    log.info("Spring AI 检索瞬时命中语义缓存 (< 5ms): kbId={}, query='{}', hitCount={}, similarity={}",
                            kbId, request.query(), cacheHit.get().hitCount(), cacheHit.get().similarity());
                    if (traceCtx != null) {
                        traceCtx.recordInstantStep("KB_CACHE", "语义缓存命中", "ok",
                                String.format("相似度 %.2f · 命中 %d 条片段（跳过向量与重排）", cacheHit.get().similarity(), cacheHit.get().chunks().size()),
                                Map.of("knowledgeBaseId", kbId, "similarity", cacheHit.get().similarity(), "hitCount", cacheHit.get().chunks().size()));
                    }
                    return cacheHit.get().chunks();
                }
            } catch (RuntimeException e) {
                log.warn("读取语义缓存失败，继续检索知识库: kbId={}", kbId, e);
            }
        }

        // 2. Query 智能理解与改写 (P2 阶段)
        boolean rewriteEnabled = Boolean.TRUE.equals(request.rewriteEnabled());
        String rewriteStepId = (rewriteEnabled && traceCtx != null)
                ? traceCtx.startStep("KB_REWRITE", "查询改写", null, Map.of("originalQuery", ChatTraceContext.truncate(request.query(), 160)))
                : null;
        QueryTransformer.TransformResult transformResult = queryTransformer.transform(request.query(), rewriteEnabled, false);
        String effectiveQuery = transformResult.rewrittenQuery();
        if (rewriteStepId != null) {
            traceCtx.finishStep(rewriteStepId,
                    transformResult.isRewritten() ? "改写为：" + ChatTraceContext.truncate(effectiveQuery, 40) : "无需改写",
                    Map.of("rewritten", transformResult.isRewritten(),
                            "effectiveQuery", ChatTraceContext.truncate(effectiveQuery, 160)));
        }

        int topK = request.topK() != null && request.topK() > 0 ? request.topK() : 3;
        double threshold = request.scoreThreshold() != null ? request.scoreThreshold() : 0.3;
        String searchMethod = request.searchMethod() != null ? request.searchMethod().toLowerCase() : "hybrid_search";
        // 页面和 Dify 的全文检索都叫 full_text_search
        if ("full_text_search".equals(searchMethod)) {
            searchMethod = "keyword_search";
        }
        // 只有明确选了 Rerank 模型模式才调用：开关默认开启，不能据此产生费用
        boolean rerankRequested = Boolean.TRUE.equals(request.rerankEnabled())
                && RERANK_MODE_MODEL.equals(request.rerankMode());
        double[] weights = "hybrid_search".equals(searchMethod)
                ? fusionWeights(request.vectorWeight(), request.keywordWeight())
                : new double[]{1.0, 1.0};
        String weightMode = null;
        if ("hybrid_search".equals(searchMethod) && isDefaultWeights(request.vectorWeight(), request.keywordWeight())) {
            boolean nameHit = false;
            try {
                nameHit = nameHint != null && nameHint.test(kbId, request.query());
            } catch (RuntimeException ignored) {
                // 名称表不可用时按问题本身判断
            }
            weightMode = weightMode(request.query(), nameHit);
            double[] auto = autoWeights(weightMode);
            if (auto != null) {
                weights = auto;
            }
        }

        // P4: 多模态查询支持 (以文搜图、以图搜图)；一次获取生效模型配置，避免重复查库
        boolean isImageQuery = "IMAGE".equalsIgnoreCase(request.queryType())
                || (request.queryImageUrl() != null && !request.queryImageUrl().isBlank());
        LocalEmbeddingService.EmbeddingProfile embedProfile = embeddingService.resolveProfile();
        int embedDim = embedProfile.dimension();
        String embedModelName = embedProfile.modelName();
        String embedStepId = traceCtx != null
                ? traceCtx.startStep("EMBEDDING", "向量模型编码", embedModelName + " · " + embedDim + "维",
                        Map.of("model", embedModelName, "dimension", embedDim, "query", ChatTraceContext.truncate(effectiveQuery, 160)))
                : null;
        float[] queryVec;
        try {
            if (isImageQuery) {
                queryVec = embeddingService.embedImage(request.queryImageUrl(), effectiveQuery, embedDim);
            } else if (embedProfile.config() != null) {
                queryVec = embeddingService.embed(effectiveQuery, embedProfile.config());
            } else {
                queryVec = embeddingService.embed(effectiveQuery, embedDim);
            }
            if (embedStepId != null) {
                traceCtx.finishStep(embedStepId, embedModelName + " · " + (queryVec != null ? queryVec.length : embedDim) + "维", null);
            }
        } catch (RuntimeException e) {
            if (embedStepId != null) {
                traceCtx.failStep(embedStepId, e.getMessage(), null);
            }
            throw e;
        }

        String searchStepId = traceCtx != null
                ? traceCtx.startStep("KB_SEARCH", "向量与全文召回", searchMethod,
                        Map.of("searchMethod", searchMethod, "topK", topK, "threshold", threshold))
                : null;

        int recallK = Math.max(50, topK * 8);
        List<String> vectorIds = new ArrayList<>();
        List<String> keywordIds = new ArrayList<>();
        Map<String, Double> vectorScoreById = new HashMap<>();
        Map<String, Double> keywordScoreById = new HashMap<>();

        boolean usedPg = false;
        int keywordDroppedByCoverage = 0;
        String keywordQuery = keywordQuery(kbId, effectiveQuery);
        if (pgChunkSearch != null && !isImageQuery) {
            if (!"keyword_search".equals(searchMethod)) {
                List<PgChunkSearch.Hit> vHits = pgChunkSearch.vectorSearch(kbId, queryVec, recallK);
                for (int i = 0; i < vHits.size(); i++) {
                    PgChunkSearch.Hit hit = vHits.get(i);
                    vectorIds.add(hit.id());
                    vectorScoreById.put(hit.id(), 1.0 - hit.distanceOrRank());
                }
            }
            List<Bm25KeywordIndex.Hit> bm25Hits = !"semantic_search".equals(searchMethod) && bm25Index != null
                    ? bm25Index.search(kbId, keywordQuery, recallK) : List.of();
            if ("hybrid_search".equals(searchMethod) && !bm25Hits.isEmpty()) {
                double minScore = bm25Index.fusionMinScore();
                double minCoverage = bm25Index.fusionMinCoverage();
                // 只命中问题里背景词（如「商场」）的切片覆盖度低，不参与融合，否则两路都出现的无关内容会被排到前面
                int before = bm25Hits.size();
                bm25Hits = bm25Hits.stream().filter(hit -> hit.score() >= minScore && hit.coverage() >= minCoverage).toList();
                keywordDroppedByCoverage = before - bm25Hits.size();
            }
            if (!bm25Hits.isEmpty()) {
                // BM25：按 jieba 分词后的词频和稀有程度打分，问题里只有部分词出现在资料中也能排出先后
                for (Bm25KeywordIndex.Hit hit : bm25Hits) {
                    keywordIds.add(hit.id());
                    keywordScoreById.put(hit.id(), hit.score());
                }
            } else if (!"semantic_search".equals(searchMethod) && keywordDroppedByCoverage == 0) {
                // BM25 有结果、只是全部因为只命中背景词被过滤时，不再退回数据库关键词匹配和按词打分补位：
                // 那两种方式没有覆盖度判断，会把刚过滤掉的无关条目（如只含「商场」的）重新带回来
                List<PgChunkSearch.Hit> kHits = pgChunkSearch.keywordSearch(kbId, keywordQuery, recallK);
                for (PgChunkSearch.Hit hit : kHits) {
                    keywordIds.add(hit.id());
                    keywordScoreById.put(hit.id(), hit.distanceOrRank());
                }
                // 数据库的关键词匹配要求整句包含或字符相似度够高，自然问句经常一条都查不到，
                // 这时混合检索会退化成只有向量一路，改用按词打分补上关键词这一路
                if ("hybrid_search".equals(searchMethod) && keywordIds.isEmpty() && !vectorIds.isEmpty()) {
                    fillKeywordRoute(kbId, effectiveQuery, recallK, keywordIds, keywordScoreById);
                }
            }
            usedPg = !vectorIds.isEmpty() || !keywordIds.isEmpty();
        }

        List<KnowledgeDocumentChunk> rankedChunks;
        if (usedPg) {
            List<String> fused = fuseIds(searchMethod, vectorIds, keywordIds, weights);
            rankedChunks = loadInOrder(fused);
        } else {
            List<KnowledgeDocumentChunk> allChunks = chunkRepository.findByKnowledgeBaseIdAndEnabledTrueOrderByChunkIndexAsc(kbId);
            if (allChunks.isEmpty()) {
                return Collections.emptyList();
            }
            List<ScoredChunk> vectorRanked = new ArrayList<>();
            List<ScoredChunk> keywordRanked = new ArrayList<>();
            for (KnowledgeDocumentChunk chunk : allChunks) {
                float[] chunkVec = embeddingService.deserializeVector(chunk.getEmbedding());
                double vectorScore = (chunkVec.length > 0) ? embeddingService.cosineSimilarity(queryVec, chunkVec) : 0.0;
                double keywordScore = keywordRetriever.computeScore(effectiveQuery, chunk.getContent());
                vectorScoreById.put(chunk.getId(), vectorScore);
                keywordScoreById.put(chunk.getId(), keywordScore);
                vectorRanked.add(new ScoredChunk(chunk, vectorScore, vectorScore, keywordScore, null, "TEXT_ONLY"));
                keywordRanked.add(new ScoredChunk(chunk, keywordScore, vectorScore, keywordScore, null, "TEXT_ONLY"));
            }
            vectorRanked.sort(Comparator.comparingDouble(ScoredChunk::finalScore).reversed());
            keywordRanked.sort(Comparator.comparingDouble(ScoredChunk::finalScore).reversed());
            int cap = Math.min(recallK, allChunks.size());
            for (int i = 0; i < cap; i++) {
                vectorIds.add(vectorRanked.get(i).chunk().getId());
                keywordIds.add(keywordRanked.get(i).chunk().getId());
            }
            List<String> fused = fuseIds(searchMethod, vectorIds, keywordIds, weights);
            Map<String, KnowledgeDocumentChunk> byId = new LinkedHashMap<>();
            for (KnowledgeDocumentChunk chunk : allChunks) {
                byId.put(chunk.getId(), chunk);
            }
            rankedChunks = new ArrayList<>();
            for (String id : fused) {
                KnowledgeDocumentChunk chunk = byId.get(id);
                if (chunk != null) {
                    rankedChunks.add(chunk);
                }
            }
        }
        if (rankedChunks.isEmpty()) {
            if (searchStepId != null) {
                traceCtx.finishStep(searchStepId, "无匹配切片", Map.of("engine", usedPg ? "PostgreSQL+BM25" : "内存扫描", "candidates", 0));
            }
            return Collections.emptyList();
        }

        List<ScoredChunk> candidates = new ArrayList<>();
        for (KnowledgeDocumentChunk chunk : rankedChunks) {
            double vectorScore = vectorScoreById.getOrDefault(chunk.getId(), 0.0);
            double keywordScore = keywordScoreById.getOrDefault(chunk.getId(),
                    keywordRetriever.computeScore(effectiveQuery, chunk.getContent()));
            double rrf = RrfFusion.scoreOf(chunk.getId(), vectorIds, keywordIds, RrfFusion.DEFAULT_K, weights[0], weights[1]);
            boolean isChunkImage = "IMAGE".equalsIgnoreCase(chunk.getChunkType())
                    || (chunk.getImageUrl() != null && !chunk.getImageUrl().isBlank());
            String matchedBy = "TEXT_ONLY";
            if (isChunkImage) {
                matchedBy = (isImageQuery || vectorScore > 0.65) ? "IMAGE_VECTOR" : "CAPTION";
            } else if (keywordScore >= vectorScore) {
                matchedBy = "KEYWORD";
            }

            boolean keep;
            if ("semantic_search".equals(searchMethod)) {
                keep = vectorScore >= threshold;
            } else if ("keyword_search".equals(searchMethod)) {
                keep = keywordScore >= Math.min(threshold, 0.2);
            } else {
                // 混合检索：向量相似度达到门槛，或在关键词结果里（已按分数和覆盖度过滤）才保留。
                // 只靠融合分不能保留：两路排名都靠后的切片融合分也大于 0，门槛会形同虚设
                // 没有数据库时（内存扫描）关键词一路是全部切片按词打分排序，没有覆盖度过滤，命中任意问题词就算
                keep = vectorScore >= threshold
                        || keywordIds.contains(chunk.getId()) && keywordScore >= (usedPg ? 0.2 : 1e-9);
            }
            if (!keep) {
                continue;
            }
            // 融合分只和融合分比较：权重为 0 的一路融合分也是 0，不能回退成向量分，否则会排到真实命中的前面
            boolean fused = vectorIds.contains(chunk.getId()) || keywordIds.contains(chunk.getId());
            candidates.add(new ScoredChunk(chunk, fused ? rrf : Math.max(vectorScore, keywordScore),
                    vectorScore, keywordScore, null, matchedBy));
        }

        List<String> retryTerms = List.of();
        int retryHits = 0;
        if (candidates.isEmpty() && "hybrid_search".equals(searchMethod) && bm25Index != null && !isImageQuery) {
            try {
                retryTerms = bm25Index.coreTerms(kbId, effectiveQuery);
                if (!retryTerms.isEmpty()) {
                    List<Bm25KeywordIndex.Hit> again = bm25Index.searchAll(kbId, retryTerms, Math.max(10, topK * 3));
                    Map<String, Double> scoreById = new HashMap<>();
                    for (Bm25KeywordIndex.Hit h : again) {
                        scoreById.put(h.id(), h.score());
                    }
                    for (KnowledgeDocumentChunk chunk : loadInOrder(again.stream().map(Bm25KeywordIndex.Hit::id).toList())) {
                        double ks = scoreById.getOrDefault(chunk.getId(), 0.0);
                        candidates.add(new ScoredChunk(chunk, ks * 0.5, vectorScoreById.getOrDefault(chunk.getId(), 0.0),
                                ks, null, "RETRY"));
                        retryHits++;
                    }
                }
            } catch (RuntimeException e) {
                log.warn("二次检索失败 kbId={}: {}", kbId, e.getMessage());
            }
        }

        if (searchStepId != null) {
            traceCtx.finishStep(searchStepId,
                    String.format("向量 %d 条 / 关键词 %d 条 → 候选 %d 条", vectorIds.size(), keywordIds.size(), candidates.size()),
                    searchDetail(usedPg, vectorIds.size(), keywordIds.size(), keywordDroppedByCoverage, candidates.size(),
                            weights, weightMode, retryTerms, retryHits, kbId, effectiveQuery));
        }

        // 排序调用 Rerank 模型；失败时保留融合排序，这次结果也不写缓存，避免降级的排序被复用
        long rerankedTokens = -1;
        boolean rerankFailed = false;
        if (rerankRequested && !isImageQuery && rerankConfigService != null) {
            Optional<RerankConfig> activeRerank = rerankConfigService.getActiveConfig();
            String rerankModelName = activeRerank.map(RerankConfig::getModelName).orElse("未配置");
            String rerankStepId = traceCtx != null
                    ? traceCtx.startStep("RERANK", "Rerank 模型重排", rerankModelName + " · 候选 " + candidates.size() + " 条",
                            Map.of("model", rerankModelName, "inputCandidates", candidates.size()))
                    : null;
            Reranked reranked = rerankCandidates(activeRerank, effectiveQuery, candidates, topK);
            if (reranked != null) {
                candidates = reranked.chunks();
                rerankedTokens = reranked.tokens();
                if (rerankStepId != null) {
                    traceCtx.finishStep(rerankStepId,
                            String.format("%s · 输出 %d 条", rerankModelName, candidates.size()),
                            Map.of("outputCandidates", candidates.size(), "tokens", rerankedTokens));
                }
            } else {
                rerankFailed = true;
                if (rerankStepId != null) {
                    traceCtx.failStep(rerankStepId, "Rerank 调用失败或未配置，已降级为融合排序", null);
                }
            }
        }

        // 3. 父子切片回溯展开与跨段去重 (P2 阶段)
        boolean expandParent = request.expandParent() == null || Boolean.TRUE.equals(request.expandParent());
        List<RetrievedChunk> candidateResults = new ArrayList<>();
        Set<String> seenParents = new HashSet<>();
        // 同一份文件重复上传时，两份的切片内容一样：只留分数高的那条，不占 topK 名额
        Set<String> seenContents = new HashSet<>();

        for (ScoredChunk sc : candidates) {
            if (candidateResults.size() >= topK * 2) {
                break;
            }

            KnowledgeDocumentChunk ch = sc.chunk();
            String sourceName = parseSourceName(ch);

            boolean parentExpanded = false;
            String finalContent = ch.getContent();
            long finalTokens = ch.getTokenCount() != null ? ch.getTokenCount() : 0L;
            // 补充索引项只用于召回：不管是否展开父块，交给模型的都是原分块内容
            boolean viaIndex = ch.indexItem();

            if ((expandParent || viaIndex) && ch.getParentContent() != null && !ch.getParentContent().isBlank()) {
                String pId = ch.getParentChunkId() != null ? ch.getParentChunkId() : ("parent_" + ch.getId());
                if (seenParents.contains(pId)) {
                    continue;
                }
                seenParents.add(pId);
                finalContent = ch.getParentContent();
                finalTokens = documentChunker.estimateTokens(finalContent);
                parentExpanded = true;
            }
            String contentKey = com.shimeta.rag.pipeline.ChunkDedup.key(finalContent);
            if (!contentKey.isEmpty() && !seenContents.add(contentKey)) {
                continue;
            }

            boolean isImage = "IMAGE".equalsIgnoreCase(ch.getChunkType()) || (ch.getImageUrl() != null && !ch.getImageUrl().isBlank());

            // Chapter 18: 原图默认不进 LLM 上下文（仅作为引用卡片与受控 URL 返回，成本控制约 1/3）
            // 当 injectImagesToLlm 为 true 时，才向内容追加 Markdown 图片语法
            if (isImage && Boolean.TRUE.equals(request.injectImagesToLlm()) && ch.getImageUrl() != null) {
                finalContent = finalContent + "\n\n![参考图片](" + ch.getImageUrl() + ")";
            }

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("segmentIndex", ch.getChunkIndex() != null ? ch.getChunkIndex() + 1 : 1);
            metadata.put("characterCount", finalContent.length());
            metadata.put("parentExpanded", parentExpanded);
            metadata.put("chunkType", ch.getChunkType() != null ? ch.getChunkType() : "CHILD");
            metadata.put("matchedBy", viaIndex ? "INDEX_ITEM" : sc.matchedBy());
            if (viaIndex) {
                metadata.put("indexQuestion", ch.getContent());
                metadata.put("indexSourceId", ch.getIndexSourceId());
            }
            if (ch.getFaqId() != null) {
                metadata.put("faqId", ch.getFaqId());
            }
            if (ch.getFigureId() != null) {
                // 图文知识库 M2：图片派生切片（或经由图片描述索引项命中），回答时带出这张图
                metadata.put("figureId", ch.getFigureId());
                if (com.shimeta.model.KnowledgeFigure.isImageItemDoc(ch.getIndexDocumentId())) {
                    // M2b 图片库：图片本身就是一条知识，按正文算预算，不受「最多 2 条图片识别切片」限制
                    metadata.put("imageItem", true);
                } else {
                    metadata.put("figureText", true);
                }
            }
            if (isImage) {
                metadata.put("isImage", true);
                metadata.put("imageUrl", ch.getImageUrl());
                metadata.put("imageCaption", ch.getImageCaption());
            }
            if (parentExpanded) {
                metadata.put("originalChildContent", ch.getContent());
                metadata.put("parentChunkId", ch.getParentChunkId());
            }
            if (transformResult.isRewritten()) {
                metadata.put("originalQuery", transformResult.originalQuery());
                metadata.put("rewrittenQuery", transformResult.rewrittenQuery());
            }

            RetrievedChunk rc = RetrievedChunk.builder()
                    .chunkId(viaIndex && ch.getIndexSourceId() != null ? ch.getIndexSourceId() : ch.getId())
                    .documentId(viaIndex || ch.getFigureId() != null ? ch.getIndexDocumentId() : ch.getDocumentId())
                    .parentChunkId(ch.getParentChunkId())
                    .sourceName(sourceName)
                    .pageNumber(ch.getChunkIndex() != null ? ch.getChunkIndex() + 1 : 1)
                    .content(finalContent)
                    .rawContent(ch.getContent())
                    .score(round4(sc.finalScore()))
                    .vectorScore(round4(sc.vectorScore()))
                    .keywordScore(round4(sc.keywordScore()))
                    .rerankScore(sc.rerankScore() != null ? round4(sc.rerankScore()) : null)
                    .matchType("hybrid_search".equals(searchMethod) ? "HYBRID" : ("keyword_search".equals(searchMethod) ? "KEYWORD" : "VECTOR"))
                    .tokenCount((int) finalTokens)
                    .imageUrl(ch.getImageUrl())
                    .imageCaption(ch.getImageCaption())
                    .matchedBy(viaIndex ? "INDEX_ITEM" : sc.matchedBy())
                    .chunkType(ch.getChunkType() != null ? ch.getChunkType() : "CHILD")
                    .metadata(metadata)
                    .build();
            candidateResults.add(rc);
        }

        // 4. P4: GraphRAG 实体多跳图谱检索增强 (GraphRAG Pilot)
        if (Boolean.TRUE.equals(request.graphSearchEnabled()) && graphRagService != null) {
            try {
                List<KnowledgeGraphTriplet> triplets = graphRagService.findRelatedTriplets(kbId, effectiveQuery);
                if (!triplets.isEmpty()) {
                    RetrievedChunk graphChunk = graphRagService.buildGraphAugmentedChunk(kbId, effectiveQuery, triplets);
                    if (graphChunk != null) {
                        candidateResults.add(0, graphChunk);
                    }
                }
            } catch (Exception e) {
                log.warn("GraphRAG 检索扩展异常: {}", e.getMessage());
            }
        }

        // 截断到 topK
        List<RetrievedChunk> topKResults = candidateResults.size() > topK
                ? candidateResults.subList(0, topK)
                : candidateResults;

        // 5. 上下文 Token 预算裁剪与动态装填 (P2 阶段 - 修复 F4 缺陷)
        ContextBudgetPruner.PruneResult pruneResult = budgetPruner.prune(topKResults, request.maxContextTokens());
        List<RetrievedChunk> finalChunks = pruneResult.prunedChunks();
        reportBudget(request, traceCtx, topK, candidateResults.size(), topKResults, pruneResult);

        long latencyMs = System.currentTimeMillis() - retrievalStart;

        // 6. P4: 异步或同步写入语义缓存 (以备下次快速命中)
        if (cacheEnabled && !rerankFailed && semanticCacheService != null && !finalChunks.isEmpty()) {
            try {
                semanticCacheService.put(kbId, request.indexVersionId(), request.query(), queryVec, finalChunks, latencyMs, null);
            } catch (RuntimeException e) {
                log.warn("写入语义缓存失败，保留本次检索结果: kbId={}", kbId, e);
            }
        }

        // 累加自研引擎检索 Token 与重排调用统计
        try {
            Optional<KnowledgeBase> kbOpt = knowledgeBaseRepository.findById(kbId);
            if (kbOpt.isPresent()) {
                KnowledgeBase kb = kbOpt.get();
                int retTokens = finalChunks.stream().mapToInt(c -> c.tokenCount() != null ? c.tokenCount() : 0).sum();
                long curRet = kb.getRetrievalTokens() != null ? kb.getRetrievalTokens() : 0L;
                kb.setRetrievalTokens(curRet + retTokens);
                if (rerankedTokens >= 0) {
                    kb.setRerankCalls(kb.getRerankCalls() + 1);
                    kb.setRerankTokens(kb.getRerankTokens() + rerankedTokens);
                }
                kb.setEstimatedCost(KnowledgeCostStatsDto.estimateCost(kb.getEmbeddingTokens(), kb.getRerankTokens()));
                knowledgeBaseRepository.save(kb);
            }
        } catch (Exception e) {
            log.warn("自研引擎更新检索 Token 统计失败: {}", e.getMessage());
        }

        return finalChunks;
    }

    /**
     * 召回测试传入的统计接收器：{@code extraParams} 里放一个可写的 Map，检索结束后写入 {@link #budgetStats} 的内容
     */
    public static final String STATS_SINK_KEY = "retrievalStatsSink";

    /**
     * Top K 到最终交给模型之间的数量变化：父块展开去重后的候选数、截到 Top K 后的数量、
     * 因 Token 预算保留和丢掉的数量。写进调用链，召回测试也显示，避免「Top K 设了 6 却只有 4 条」看不出原因
     */
    static Map<String, Object> budgetStats(int topK, int candidates, List<RetrievedChunk> topKResults,
                                           ContextBudgetPruner.PruneResult pruneResult, Integer maxContextTokens) {
        int budget = maxContextTokens != null && maxContextTokens > 0 ? maxContextTokens : ContextBudgetPruner.DEFAULT_MAX_CONTEXT_TOKENS;
        boolean truncated = pruneResult.prunedChunks().stream()
                .anyMatch(c -> c.content() != null && c.content().endsWith("[按Token预算截断]"));
        long parentExpanded = topKResults.stream()
                .filter(c -> c.metadata() != null && Boolean.TRUE.equals(c.metadata().get("parentExpanded")))
                .count();
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("topK", topK);
        stats.put("candidates", candidates);
        stats.put("afterTopK", topKResults.size());
        stats.put("kept", pruneResult.keptCount());
        stats.put("droppedByBudget", pruneResult.droppedCount());
        stats.put("truncated", truncated);
        stats.put("parentExpanded", parentExpanded);
        stats.put("budgetTokens", budget);
        stats.put("usedTokens", pruneResult.totalTokens());
        return stats;
    }

    /** 预算统计的一句话说明，例如「Top K 6 → 交给模型 4 条，预算不足丢掉 2 条（已用 2850 / 3000 tokens）」 */
    public static String budgetSummaryText(Map<String, Object> stats) {
        return budgetSummary(stats);
    }

    static String budgetSummary(Map<String, Object> s) {
        int topK = (int) s.get("topK");
        int afterTopK = (int) s.get("afterTopK");
        int kept = (int) s.get("kept");
        int dropped = (int) s.get("droppedByBudget");
        StringBuilder sb = new StringBuilder("Top K ").append(topK).append(" → 交给模型 ").append(kept).append(" 条");
        List<String> notes = new ArrayList<>();
        if (afterTopK < topK) {
            notes.add("可用片段只有 " + afterTopK + " 条");
        }
        if (dropped > 0) {
            notes.add("预算不足丢掉 " + dropped + " 条");
        }
        if (Boolean.TRUE.equals(s.get("truncated"))) {
            notes.add("第一条按预算截断");
        }
        if (!notes.isEmpty()) {
            sb.append("，").append(String.join("，", notes));
        }
        return sb.append("（已用 ").append(s.get("usedTokens")).append(" / ").append(s.get("budgetTokens")).append(" tokens）").toString();
    }

    @SuppressWarnings("unchecked")
    private void reportBudget(RetrievalRequest request, ChatTraceContext traceCtx, int topK, int candidates,
                              List<RetrievedChunk> topKResults, ContextBudgetPruner.PruneResult pruneResult) {
        Map<String, Object> stats = budgetStats(topK, candidates, topKResults, pruneResult, request.maxContextTokens());
        if (traceCtx != null) {
            int dropped = (int) stats.get("droppedByBudget");
            // 调用链只认 ok / error / running；丢掉片段不算出错，原因写在说明里
            traceCtx.recordInstantStep("KB_BUDGET", "上下文预算装填", "ok", budgetSummary(stats), stats);
        }
        Object sink = request.extraParams() != null ? request.extraParams().get(STATS_SINK_KEY) : null;
        if (sink instanceof Map<?, ?> map) {
            try {
                ((Map<String, Object>) map).putAll(stats);
            } catch (UnsupportedOperationException ignored) {
                // 调用方传了只读 Map，不写统计
            }
        }
    }

    /**
     * P4 多模态扩展：历史图片向量回填与重计算 (Chapter 18)
     */
    @Transactional
    public int reembedImages(String kbId) {
        if (kbId == null || kbId.isBlank()) {
            return 0;
        }
        List<KnowledgeDocumentChunk> chunks = chunkRepository.findByKnowledgeBaseIdAndEnabledTrueOrderByChunkIndexAsc(kbId);
        int count = 0;
        for (KnowledgeDocumentChunk ch : chunks) {
            if ("IMAGE".equalsIgnoreCase(ch.getChunkType()) || (ch.getImageUrl() != null && !ch.getImageUrl().isBlank())) {
                float[] vec = embeddingService.embedImage(ch.getImageUrl(), ch.getImageCaption());
                applyEmbedding(ch, vec);
                ch.setMatchedBy("IMAGE_VECTOR");
                chunkRepository.save(ch);
                count++;
            }
        }
        if (semanticCacheService != null) {
            semanticCacheService.clearCache(kbId);
        }
        log.info("图片向量回填重计算完成: kbId={}, count={}", kbId, count);
        return count;
    }

    private void applyEmbedding(KnowledgeDocumentChunk chunk, float[] vector) {
        chunk.setEmbedding(embeddingService.serializeVector(vector));
        chunk.setEmbeddingDim(vector != null ? vector.length : null);
    }

    /** 调用当前生效的 Rerank 模型重排候选切片；没有生效配置或调用失败时返回 null */
    private Reranked rerankCandidates(Optional<RerankConfig> config, String query, List<ScoredChunk> candidates, int topK) {
        if (config == null || config.isEmpty()) {
            log.warn("知识库选择了 Rerank 模型模式，但模型网关没有生效的 Rerank 配置，退回融合排序");
            return null;
        }
        if (candidates.isEmpty()) {
            return new Reranked(candidates, 0);
        }
        // 候选越多费用越高，只重排融合排序靠前的部分
        int limit = Math.min(RERANK_MAX_CANDIDATES, Math.max(RERANK_MIN_CANDIDATES, topK * 4));
        List<ScoredChunk> inputs = candidates.subList(0, Math.min(limit, candidates.size()));
        List<String> documents = new ArrayList<>(inputs.size());
        for (ScoredChunk sc : inputs) {
            String text = sc.chunk().getContent() != null ? sc.chunk().getContent() : "";
            documents.add(text.length() > RERANK_MAX_DOCUMENT_CHARS ? text.substring(0, RERANK_MAX_DOCUMENT_CHARS) : text);
        }
        try {
            RerankConfigService.Result result;
            try {
                result = rerankConfigService.rerank(config.get(), query, documents);
            } catch (Exception primaryError) {
                // 生效的 Rerank 失败：有备用时改用备用，都失败再退回融合排序
                var fallback = rerankConfigService.getFallbackConfig();
                if (fallback.isEmpty()) {
                    throw primaryError;
                }
                log.warn("Rerank 模型 {} 调用失败（{}），改用备用 {}", config.get().getModelName(), primaryError.getMessage(),
                        fallback.get().getModelName());
                result = rerankConfigService.rerank(fallback.get(), query, documents);
            }
            List<ScoredChunk> ranked = new ArrayList<>(result.hits().size());
            for (RerankConfigService.Hit hit : result.hits()) {
                ScoredChunk sc = inputs.get(hit.index());
                ranked.add(new ScoredChunk(sc.chunk(), hit.score(), sc.vectorScore(), sc.keywordScore(), hit.score(), sc.matchedBy()));
            }
            long tokens = result.totalTokens() > 0 ? result.totalTokens()
                    : documents.stream().mapToLong(documentChunker::estimateTokens).sum() + documentChunker.estimateTokens(query);
            return new Reranked(ranked, tokens);
        } catch (Exception e) {
            log.warn("调用 Rerank 模型失败，退回融合排序: model={}, err={}", config.get().getModelName(), e.getMessage());
            return null;
        }
    }

    private void fillKeywordRoute(String kbId, String query, int limit, List<String> keywordIds, Map<String, Double> scoreById) {
        Map<String, Double> scores = new HashMap<>();
        for (KnowledgeDocumentChunkRepository.ChunkText chunk : chunkRepository.findTextByKnowledgeBaseId(kbId)) {
            double score = keywordRetriever.computeScore(query, chunk.getContent());
            if (score >= KEYWORD_ROUTE_MIN_SCORE) {
                scores.put(chunk.getId(), score);
            }
        }
        scores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(limit)
                .forEach(entry -> {
                    keywordIds.add(entry.getKey());
                    scoreById.put(entry.getKey(), entry.getValue());
                });
    }

    /** 权重换算成总和为 2：语义和关键词各占 50% 时与未加权的 RRF 得分相同 */
    /** v2.3.0：问题里是否出现了结构化条目的名称（由结构化条目服务注入；为空时不判断） */
    private java.util.function.BiPredicate<String, String> nameHint;

    /** 问题里用别名叫到的条目的标准名：关键词检索时一起查 */
    private java.util.function.BiFunction<String, String, List<String>> aliasExpander;

    public void setAliasExpander(java.util.function.BiFunction<String, String, List<String>> aliasExpander) {
        this.aliasExpander = aliasExpander;
    }

    private String keywordQuery(String kbId, String query) {
        if (aliasExpander == null) {
            return query;
        }
        try {
            List<String> names = aliasExpander.apply(kbId, query);
            return names.isEmpty() ? query : query + " " + String.join(" ", names);
        } catch (RuntimeException e) {
            return query;
        }
    }

    public void setNameHint(java.util.function.BiPredicate<String, String> nameHint) {
        this.nameHint = nameHint;
    }

    static final String WEIGHT_NAME = "NAME";
    static final String WEIGHT_HOWTO = "HOWTO";
    private static final java.util.regex.Pattern CODE_LIKE = java.util.regex.Pattern.compile(
            "[A-Za-z]{1,10}[-_ ]?\\d{2,}|[A-Za-z]+\\d+(?:\\.\\d+)+|\\d{4,}|[A-Z]{2,}[0-9A-Z\\-]*");
    /** 两个以上连续的字母数字且至少一个字母（英文名、缩写、型号） */
    private static final java.util.regex.Pattern LATIN_WORD = java.util.regex.Pattern.compile(
            "(?<![A-Za-z0-9])(?=[0-9]*[A-Za-z])[A-Za-z0-9]{2,}");
    private static final java.util.regex.Pattern HOWTO = java.util.regex.Pattern.compile("怎么|如何|怎样|步骤|操作|设置|方法|流程|为什么|原因");

    static boolean isDefaultWeights(Double vectorWeight, Double keywordWeight) {
        return (vectorWeight == null || Math.abs(vectorWeight - 0.5) < 1e-6) && (keywordWeight == null || Math.abs(keywordWeight - 0.5) < 1e-6);
    }

    /**
     * 自动权重（知识库保持默认 5:5 时才用，手动调过就按手动的）：问店名、品牌、型号、编号时偏关键词 3:7，
     * 问怎么操作、为什么时偏语义 6:4，其他保持 5:5。数值先按经验定，后续用评测集校准。
     */
    static String weightMode(String query, boolean nameHit) {
        if (query == null) {
            return null;
        }
        if (nameHit || CODE_LIKE.matcher(query).find() || LATIN_WORD.matcher(query).find()) {
            return WEIGHT_NAME;
        }
        if (HOWTO.matcher(query).find() && query.strip().length() >= 6) {
            return WEIGHT_HOWTO;
        }
        return null;
    }

    static double[] autoWeights(String mode) {
        if (WEIGHT_NAME.equals(mode)) {
            return new double[]{0.3, 0.7};
        }
        if (WEIGHT_HOWTO.equals(mode)) {
            return new double[]{0.6, 0.4};
        }
        return null;
    }

    private static double[] fusionWeights(Double vectorWeight, Double keywordWeight) {
        double vector = vectorWeight != null ? Math.max(0, vectorWeight) : 0.5;
        double keyword = keywordWeight != null ? Math.max(0, keywordWeight) : 0.5;
        double sum = vector + keyword;
        return sum > 0 ? new double[]{vector / sum * 2, keyword / sum * 2} : new double[]{1.0, 1.0};
    }

    private List<String> fuseIds(String searchMethod, List<String> vectorIds, List<String> keywordIds, double[] weights) {
        if ("semantic_search".equals(searchMethod)) {
            return vectorIds;
        }
        if ("keyword_search".equals(searchMethod)) {
            return keywordIds;
        }
        return RrfFusion.fuse(vectorIds, keywordIds, RrfFusion.DEFAULT_K, weights[0], weights[1]);
    }

    /** 检索诊断（调用链「向量与全文召回」）：两路条数、覆盖度过滤、权重和原因、二次检索、长词拆分 */
    private Map<String, Object> searchDetail(boolean usedPg, int vectorHits, int keywordHits, int dropped, int candidates,
                                             double[] weights, String weightMode, List<String> retryTerms, int retryHits,
                                             String kbId, String query) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("engine", usedPg ? "PostgreSQL+BM25" : "内存扫描");
        d.put("vectorHits", vectorHits);
        d.put("keywordHits", keywordHits);
        d.put("keywordDroppedByCoverage", dropped);
        d.put("candidates", candidates);
        d.put("fusionWeights", String.format("%.1f : %.1f", weights[0], weights[1]));
        if (weightMode != null) {
            d.put("weightMode", WEIGHT_NAME.equals(weightMode) ? "问名称或型号，偏关键词" : "问操作方法，偏语义");
        }
        if (!retryTerms.isEmpty()) {
            d.put("retryTerms", retryTerms);
            d.put("retryHits", retryHits);
        }
        if (bm25Index != null) {
            try {
                Map<String, List<String>> exp = bm25Index.expansions(kbId, query);
                d.put("queryTokens", new ArrayList<>(exp.keySet()));
                Map<String, List<String>> split = new LinkedHashMap<>();
                exp.forEach((k, v) -> {
                    if (!v.isEmpty()) {
                        split.put(k, v);
                    }
                });
                if (!split.isEmpty()) {
                    d.put("subTerms", split);
                }
            } catch (RuntimeException ignored) {
                // 诊断信息取不到不影响检索
            }
        }
        return d;
    }

    private List<KnowledgeDocumentChunk> loadInOrder(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, KnowledgeDocumentChunk> byId = new LinkedHashMap<>();
        for (KnowledgeDocumentChunk chunk : chunkRepository.findAllById(ids)) {
            byId.put(chunk.getId(), chunk);
        }
        List<KnowledgeDocumentChunk> ordered = new ArrayList<>();
        for (String id : ids) {
            KnowledgeDocumentChunk chunk = byId.get(id);
            if (chunk != null) {
                ordered.add(chunk);
            }
        }
        return ordered;
    }

    private String resolveKnowledgeBaseId(String externalDatasetId) {
        if (externalDatasetId == null || externalDatasetId.isBlank()) {
            return null;
        }
        Optional<KnowledgeBase> byExt = knowledgeBaseRepository.findByExternalDatasetId(externalDatasetId);
        if (byExt.isPresent()) {
            return byExt.get().getId();
        }
        Optional<KnowledgeBase> byId = knowledgeBaseRepository.findById(externalDatasetId);
        return byId.map(KnowledgeBase::getId).orElse(externalDatasetId);
    }

    private String extractText(MultipartFile file) {
        try {
            byte[] bytes = file.getBytes();
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("提取上传文件文本失败: {}", e.getMessage());
            return "";
        }
    }

    private String parseSourceName(KnowledgeDocumentChunk chunk) {
        if (chunk.getMetadataJson() != null && !chunk.getMetadataJson().isBlank()) {
            try {
                Map<String, Object> map = objectMapper.readValue(chunk.getMetadataJson(), new TypeReference<Map<String, Object>>() {});
                Object name = map.get("sourceName");
                if (name != null) return name.toString();
            } catch (Exception ignored) {}
        }
        if (chunk.getFaqId() != null) {
            return "业务 FAQ 问答";
        }
        return "自研文档 #" + (chunk.getDocumentId() != null ? chunk.getDocumentId().substring(0, Math.min(chunk.getDocumentId().length(), 8)) : "chunk");
    }

    private double round4(double val) {
        return Math.round(val * 10000.0) / 10000.0;
    }

    private record ScoredChunk(
            KnowledgeDocumentChunk chunk,
            double finalScore,
            double vectorScore,
            double keywordScore,
            Double rerankScore,
            String matchedBy
    ) {}

    private record Reranked(List<ScoredChunk> chunks, long tokens) {}
}
