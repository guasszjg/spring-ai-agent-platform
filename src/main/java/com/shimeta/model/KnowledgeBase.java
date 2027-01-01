package com.shimeta.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "knowledge_bases")
@JsonIgnoreProperties({"hibernateLazyInitializer", "handler"})
public class KnowledgeBase {

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(length = 64)
    private String avatar = "📚";

    /**
     * 知识来源：SPRING_AI 通用知识库，DIFY 外部 Dify 知识库。创建后不可更改
     */
    @Column(length = 32, nullable = false)
    private String provider = "SPRING_AI";

    /**
     * 外部 Dify Dataset ID (1对1映射)
     */
    @Column(length = 128)
    private String externalDatasetId;

    @Column(length = 64)
    private String indexingTechnique = "high_quality";

    @Column(length = 32)
    private String permission = "only_me";

    private Integer documentCount = 0;

    private Long wordCount = 0L;

    private Integer faqCount = 0;

    private Boolean enabled = true;

    @Column(length = 120)
    private String embeddingModel = "text-embedding-v3";

    @Column(length = 64)
    private String embeddingProvider = "langgenius/tongyi/tongyi";

    @Column(length = 32)
    private String searchMethod = "hybrid_search";

    private Integer topK = 3;

    private Boolean rerankEnabled = true;

    @Column(length = 32)
    private String rerankMode = "weighted_score";

    @Column(length = 64)
    private String rerankModel = "qwen3-rerank";

    @Column(length = 64)
    private String rerankModelProvider = "langgenius/tongyi/tongyi";

    private Double vectorWeight = 0.5;

    private Double keywordWeight = 0.5;

    @Column(name = "score_threshold")
    private Double scoreThreshold = 0.5;

    @Column(name = "active_index_version_id", length = 64)
    private String activeIndexVersionId;

    @Column(name = "source_snapshot_no")
    private Integer sourceSnapshotNo = 1;

    @Column(name = "owner_id", length = 64)
    private String ownerId;

    @Column(name = "owner_username", length = 64)
    private String ownerUsername;

    @Column(name = "is_system")
    private Boolean isSystem = false;

    @Column(name = "embedding_tokens")
    private Long embeddingTokens = 0L;

    @Column(name = "retrieval_tokens")
    private Long retrievalTokens = 0L;

    @Column(name = "rerank_calls")
    private Long rerankCalls = 0L;

    @Column(name = "rerank_tokens")
    private Long rerankTokens = 0L;

    @Column(name = "estimated_cost")
    private Double estimatedCost = 0.0;

    // ==================== 图文知识库（V75）：为空或 TEXT 是纯文字模式，和升级前一样 ====================

    public static final String MODE_TEXT = "TEXT";
    public static final String MODE_TEXT_IMAGE = "TEXT_IMAGE";

    @Column(name = "content_mode", length = 16)
    private String contentMode;

    /** OCR / VLM / OCR_THEN_VLM；为空表示 VLM 优先（有图片识别模型用模型，否则用 OCR） */
    @Column(name = "image_recognition", length = 16)
    private String imageRecognition;

    /** 知识库单独选的图片识别模型；为空跟随「按用途设置默认模型 › 图片识别」 */
    @Column(name = "image_recognition_provider_id", length = 64)
    private String imageRecognitionProviderId;

    @Column(name = "image_recognition_model", length = 200)
    private String imageRecognitionModel;

    /** 每个文档最多识别的图片数；为空用默认值 */
    @Column(name = "image_limit")
    private Integer imageLimit;

    /** 允许把图片发给云端模型或云端 OCR 识别（只有管理员能改） */
    @Column(name = "cloud_image_recognition_allowed", nullable = false)
    private Boolean cloudImageRecognitionAllowed = false;

    /** M2：图中原样文字作为派生切片参与检索 */
    @Column(name = "image_text_retrieval_enabled", nullable = false)
    private Boolean imageTextRetrievalEnabled = false;

    /** M2：模型生成的图片描述作为检索用索引项参与召回（描述本身不交给问答模型） */
    @Column(name = "image_description_retrieval_enabled", nullable = false)
    private Boolean imageDescriptionRetrievalEnabled = true;

    @Column(name = "image_recognition_calls", nullable = false)
    private Long imageRecognitionCalls = 0L;

    @Column(name = "image_recognition_tokens", nullable = false)
    private Long imageRecognitionTokens = 0L;

    public boolean textImageMode() {
        return MODE_TEXT_IMAGE.equalsIgnoreCase(contentMode);
    }

    public String getContentMode() { return contentMode; }
    public void setContentMode(String contentMode) { this.contentMode = contentMode; }
    public String getImageRecognition() { return imageRecognition; }
    public void setImageRecognition(String imageRecognition) { this.imageRecognition = imageRecognition; }
    public String getImageRecognitionProviderId() { return imageRecognitionProviderId; }
    public void setImageRecognitionProviderId(String imageRecognitionProviderId) { this.imageRecognitionProviderId = imageRecognitionProviderId; }
    public String getImageRecognitionModel() { return imageRecognitionModel; }
    public void setImageRecognitionModel(String imageRecognitionModel) { this.imageRecognitionModel = imageRecognitionModel; }
    public Integer getImageLimit() { return imageLimit; }
    public void setImageLimit(Integer imageLimit) { this.imageLimit = imageLimit; }
    public Boolean getCloudImageRecognitionAllowed() { return cloudImageRecognitionAllowed; }
    public void setCloudImageRecognitionAllowed(Boolean cloudImageRecognitionAllowed) { this.cloudImageRecognitionAllowed = cloudImageRecognitionAllowed; }
    public Boolean getImageTextRetrievalEnabled() { return imageTextRetrievalEnabled; }
    public void setImageTextRetrievalEnabled(Boolean imageTextRetrievalEnabled) { this.imageTextRetrievalEnabled = imageTextRetrievalEnabled; }
    /** 视觉模型复核待确认的图（V83，默认关）：用图片识别模型看图，从候选段落里选一段 */
    @Column(name = "figure_vlm_review", nullable = false)
    private Boolean figureVlmReview = false;

    /** v2.3.0：回答「有哪些」「多少家」时用结构化条目整理名单（V87，默认开，有条目才起作用） */
    @Column(name = "entity_answer", nullable = false)
    private Boolean entityAnswer = true;

    /** v4.0：哪些字段的值算别名（逗号分开的字段词），空用默认值 */
    @Column(name = "entity_alias_keys", length = 300)
    private String entityAliasKeys;

    /** v4.0：名称只差一个字时让回答先反问「您是问××吗」，默认关 */
    @Column(name = "entity_typo_suggest", nullable = false)
    private Boolean entityTypoSuggest = false;

    public Boolean getEntityAnswer() { return entityAnswer; }
    public String getEntityAliasKeys() { return entityAliasKeys; }
    public void setEntityAliasKeys(String entityAliasKeys) { this.entityAliasKeys = entityAliasKeys; }
    public Boolean getEntityTypoSuggest() { return entityTypoSuggest; }
    public void setEntityTypoSuggest(Boolean entityTypoSuggest) { this.entityTypoSuggest = entityTypoSuggest; }
    public void setEntityAnswer(Boolean entityAnswer) { this.entityAnswer = entityAnswer; }

    /** M4 以图检索（V85，默认关）：用图片向量按画面内容找图；门槛为空用默认值 */
    @Column(name = "figure_vector_search", nullable = false)
    private Boolean figureVectorSearch = false;

    @Column(name = "figure_vector_threshold")
    private Double figureVectorThreshold;

    public Boolean getFigureVectorSearch() { return figureVectorSearch; }
    public void setFigureVectorSearch(Boolean figureVectorSearch) { this.figureVectorSearch = figureVectorSearch; }
    public Double getFigureVectorThreshold() { return figureVectorThreshold; }
    public void setFigureVectorThreshold(Double figureVectorThreshold) { this.figureVectorThreshold = figureVectorThreshold; }

    public Boolean getFigureVlmReview() { return figureVlmReview; }
    public void setFigureVlmReview(Boolean figureVlmReview) { this.figureVlmReview = figureVlmReview; }

    public Boolean getImageDescriptionRetrievalEnabled() { return imageDescriptionRetrievalEnabled; }
    public void setImageDescriptionRetrievalEnabled(Boolean imageDescriptionRetrievalEnabled) { this.imageDescriptionRetrievalEnabled = imageDescriptionRetrievalEnabled; }
    public Long getImageRecognitionCalls() { return imageRecognitionCalls; }
    public void setImageRecognitionCalls(Long imageRecognitionCalls) { this.imageRecognitionCalls = imageRecognitionCalls; }
    public Long getImageRecognitionTokens() { return imageRecognitionTokens; }
    public void setImageRecognitionTokens(Long imageRecognitionTokens) { this.imageRecognitionTokens = imageRecognitionTokens; }

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    @PrePersist
    public void prePersist() {
        if (this.id == null || this.id.isBlank()) {
            this.id = "kb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        }
        if (this.avatar == null || this.avatar.isBlank()) {
            this.avatar = "📚";
        }
        if (this.provider == null || this.provider.isBlank()) {
            this.provider = "SPRING_AI";
        }
        if (this.indexingTechnique == null) {
            this.indexingTechnique = "high_quality";
        }
        if (this.permission == null) {
            this.permission = "only_me";
        }
        if (this.documentCount == null) {
            this.documentCount = 0;
        }
        if (this.wordCount == null) {
            this.wordCount = 0L;
        }
        if (this.faqCount == null) {
            this.faqCount = 0;
        }
        if (this.enabled == null) {
            this.enabled = true;
        }
        if (this.embeddingModel == null || this.embeddingModel.isBlank()) {
            this.embeddingModel = "text-embedding-v3";
        }
        if (this.embeddingProvider == null || this.embeddingProvider.isBlank()) {
            this.embeddingProvider = "langgenius/tongyi/tongyi";
        }
        if (this.searchMethod == null || this.searchMethod.isBlank()) {
            this.searchMethod = "hybrid_search";
        }
        if (this.topK == null || this.topK <= 0) {
            this.topK = 3;
        }
        if (this.rerankEnabled == null) {
            this.rerankEnabled = true;
        }
        if (this.rerankMode == null || this.rerankMode.isBlank()) {
            this.rerankMode = "weighted_score";
        }
        if (this.rerankModel == null || this.rerankModel.isBlank()) {
            this.rerankModel = "qwen3-rerank";
        }
        if (this.rerankModelProvider == null || this.rerankModelProvider.isBlank()) {
            this.rerankModelProvider = "langgenius/tongyi/tongyi";
        }
        if (this.vectorWeight == null || this.vectorWeight <= 0) {
            this.vectorWeight = 0.5;
        }
        if (this.keywordWeight == null || this.keywordWeight <= 0) {
            this.keywordWeight = 0.5;
        }
        if (this.scoreThreshold == null || this.scoreThreshold <= 0) {
            this.scoreThreshold = 0.5;
        }
        if (this.sourceSnapshotNo == null || this.sourceSnapshotNo <= 0) {
            this.sourceSnapshotNo = 1;
        }
        LocalDateTime now = LocalDateTime.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    public void preUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    public KnowledgeBase() {
    }

    public KnowledgeBase(String name, String description, String avatar, String provider, String externalDatasetId) {
        this.name = name;
        this.description = description;
        this.avatar = avatar;
        this.provider = provider;
        this.externalDatasetId = externalDatasetId;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getAvatar() {
        return avatar;
    }

    public void setAvatar(String avatar) {
        this.avatar = avatar;
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getExternalDatasetId() {
        return externalDatasetId;
    }

    public void setExternalDatasetId(String externalDatasetId) {
        this.externalDatasetId = externalDatasetId;
    }

    public String getIndexingTechnique() {
        return indexingTechnique;
    }

    public void setIndexingTechnique(String indexingTechnique) {
        this.indexingTechnique = indexingTechnique;
    }

    public String getPermission() {
        return permission;
    }

    public void setPermission(String permission) {
        this.permission = permission;
    }

    public Integer getDocumentCount() {
        return documentCount;
    }

    public void setDocumentCount(Integer documentCount) {
        this.documentCount = documentCount;
    }

    public Long getWordCount() {
        return wordCount;
    }

    public void setWordCount(Long wordCount) {
        this.wordCount = wordCount;
    }

    public Integer getFaqCount() {
        return faqCount;
    }

    public void setFaqCount(Integer faqCount) {
        this.faqCount = faqCount;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getEmbeddingModel() {
        return embeddingModel;
    }

    public void setEmbeddingModel(String embeddingModel) {
        this.embeddingModel = embeddingModel;
    }

    public String getEmbeddingProvider() {
        return embeddingProvider;
    }

    public void setEmbeddingProvider(String embeddingProvider) {
        this.embeddingProvider = embeddingProvider;
    }

    public String getSearchMethod() {
        return searchMethod;
    }

    public void setSearchMethod(String searchMethod) {
        this.searchMethod = searchMethod;
    }

    public Integer getTopK() {
        return topK;
    }

    public void setTopK(Integer topK) {
        this.topK = topK;
    }

    public Boolean getRerankEnabled() {
        return rerankEnabled;
    }

    public void setRerankEnabled(Boolean rerankEnabled) {
        this.rerankEnabled = rerankEnabled;
    }

    public String getRerankMode() {
        return rerankMode;
    }

    public void setRerankMode(String rerankMode) {
        this.rerankMode = rerankMode;
    }

    public String getRerankModel() {
        return rerankModel;
    }

    public void setRerankModel(String rerankModel) {
        this.rerankModel = rerankModel;
    }

    public String getRerankModelProvider() {
        return rerankModelProvider;
    }

    public void setRerankModelProvider(String rerankModelProvider) {
        this.rerankModelProvider = rerankModelProvider;
    }

    public Double getVectorWeight() {
        return vectorWeight;
    }

    public void setVectorWeight(Double vectorWeight) {
        this.vectorWeight = vectorWeight;
    }

    public Double getKeywordWeight() {
        return keywordWeight;
    }

    public void setKeywordWeight(Double keywordWeight) {
        this.keywordWeight = keywordWeight;
    }

    public String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(String ownerId) {
        this.ownerId = ownerId;
    }

    public String getOwnerUsername() {
        return ownerUsername;
    }

    public void setOwnerUsername(String ownerUsername) {
        this.ownerUsername = ownerUsername;
    }

    public Boolean getIsSystem() {
        return isSystem;
    }

    public void setIsSystem(Boolean isSystem) {
        this.isSystem = isSystem;
    }

    public Double getScoreThreshold() {
        return scoreThreshold;
    }

    public void setScoreThreshold(Double scoreThreshold) {
        this.scoreThreshold = scoreThreshold;
    }

    public String getActiveIndexVersionId() {
        return activeIndexVersionId;
    }

    public void setActiveIndexVersionId(String activeIndexVersionId) {
        this.activeIndexVersionId = activeIndexVersionId;
    }

    public Integer getSourceSnapshotNo() {
        return sourceSnapshotNo;
    }

    public void setSourceSnapshotNo(Integer sourceSnapshotNo) {
        this.sourceSnapshotNo = sourceSnapshotNo;
    }

    public Long getEmbeddingTokens() {
        return embeddingTokens != null ? embeddingTokens : 0L;
    }

    public void setEmbeddingTokens(Long embeddingTokens) {
        this.embeddingTokens = embeddingTokens;
    }

    public Long getRetrievalTokens() {
        return retrievalTokens != null ? retrievalTokens : 0L;
    }

    public void setRetrievalTokens(Long retrievalTokens) {
        this.retrievalTokens = retrievalTokens;
    }

    public Long getRerankCalls() {
        return rerankCalls != null ? rerankCalls : 0L;
    }

    public void setRerankCalls(Long rerankCalls) {
        this.rerankCalls = rerankCalls;
    }

    public Long getRerankTokens() {
        return rerankTokens != null ? rerankTokens : 0L;
    }

    public void setRerankTokens(Long rerankTokens) {
        this.rerankTokens = rerankTokens;
    }

    public Double getEstimatedCost() {
        return estimatedCost != null ? estimatedCost : 0.0;
    }

    public void setEstimatedCost(Double estimatedCost) {
        this.estimatedCost = estimatedCost;
    }
}
