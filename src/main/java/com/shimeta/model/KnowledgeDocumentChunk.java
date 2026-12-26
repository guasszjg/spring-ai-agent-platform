package com.shimeta.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 平台自研 RAG 引擎的物理分段切片实体 (Chunk)
 * 支持存储分段文本、Token预估量、多维向量 Embedding 与元数据
 */
@Entity
@Table(name = "knowledge_document_chunks", indexes = {
    @Index(name = "idx_kdc_kb_id", columnList = "knowledgeBaseId"),
    @Index(name = "idx_kdc_doc_id", columnList = "documentId"),
    @Index(name = "idx_kdc_faq_id", columnList = "faqId"),
    @Index(name = "idx_kdc_kb_chunk", columnList = "knowledgeBaseId, chunkIndex")
})
@JsonIgnoreProperties({"hibernateLazyInitializer", "handler"})
public class KnowledgeDocumentChunk {

    @Id
    @Column(length = 64)
    private String id;

    @Column(nullable = false, length = 64)
    private String knowledgeBaseId;

    @Column(length = 64)
    private String documentId;

    @Column(length = 64)
    private String faqId;

    @Column(nullable = false)
    private Integer chunkIndex = 0;

    @Column(columnDefinition = "TEXT", nullable = false)
    private String content;

    private Integer characterCount = 0;

    private Long tokenCount = 0L;

    /**
     * 父块标识（用于父子切分展开，可为空）
     */
    @Column(length = 64)
    private String parentChunkId;

    /**
     * 父块完整内容（展开时使用）
     */
    @Column(columnDefinition = "TEXT")
    private String parentContent;

    /**
     * 切片类型：STANDALONE (独立切片), PARENT (父块), CHILD (子块)
     */
    @Column(length = 32)
    private String chunkType = "CHILD";

    /**
     * 向量值 (JSON Array 字符串或紧凑浮点格式)，支持 1024 维密集向量
     */
    @Column(columnDefinition = "TEXT")
    private String embedding;

    @Column(name = "embedding_dim")
    private Integer embeddingDim;

    /**
     * 扩展元数据 (JSON)，包含 sourceName, pageNumber 等
     */
    @Column(columnDefinition = "TEXT")
    private String metadataJson;

    /** 上下文标题「文档名 › 章 › 节」，只用于向量化和关键词检索 */
    @Column(name = "context_title", length = 300)
    private String contextTitle;

    public String getContextTitle() { return contextTitle; }
    public void setContextTitle(String contextTitle) { this.contextTitle = contextTitle; }

    /**
     * P4 多模态扩展：图片受控访问地址/URL（Chapter 18）
     */
    @Column(length = 512)
    private String imageUrl;

    /**
     * P4 多模态扩展：图片 VLM Caption 描述文本（用于双描述与文本召回）
     */
    @Column(columnDefinition = "TEXT")
    private String imageCaption;

    /**
     * 图片宽度（像素，可为空）
     */
    private Integer imageWidth;

    /**
     * 图片高度（像素，可为空）
     */
    private Integer imageHeight;

    /**
     * 检索命中依据：TEXT_ONLY, IMAGE_VECTOR, CAPTION, HYBRID
     */
    @Column(length = 32)
    private String matchedBy;

    @Column(nullable = false)
    private Boolean enabled = true;

    /** 补充索引项（chunkType = INDEX）指向的原分块 ID；普通切片为空 */
    @Column(name = "index_source_id", length = 64)
    private String indexSourceId;

    /** 补充索引项所属的文档（documentId 留空，避免出现在文档详情里）；普通切片为空 */
    @Column(name = "index_document_id", length = 64)
    private String indexDocumentId;

    public String getIndexSourceId() { return indexSourceId; }
    public void setIndexSourceId(String indexSourceId) { this.indexSourceId = indexSourceId; }
    public String getIndexDocumentId() { return indexDocumentId; }
    public void setIndexDocumentId(String indexDocumentId) { this.indexDocumentId = indexDocumentId; }

    /** 图文知识库 M2：图片派生切片（chunkType = FIGURE）和图片描述索引项指向的图片 ID；其他切片为空 */
    @Column(name = "figure_id", length = 64)
    private String figureId;

    public String getFigureId() { return figureId; }
    public void setFigureId(String figureId) { this.figureId = figureId; }

    public static final String TYPE_INDEX = "INDEX";
    public static final String TYPE_FIGURE = "FIGURE";

    public boolean indexItem() {
        return TYPE_INDEX.equalsIgnoreCase(chunkType);
    }

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    @PrePersist
    public void prePersist() {
        if (id == null || id.isBlank()) {
            id = UUID.randomUUID().toString();
        }
        if (enabled == null) {
            enabled = true;
        }
        if (chunkIndex == null) {
            chunkIndex = 0;
        }
        if (content != null) {
            characterCount = content.length();
        }
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
    }

    @PreUpdate
    public void preUpdate() {
        updatedAt = LocalDateTime.now();
        if (content != null) {
            characterCount = content.length();
        }
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getKnowledgeBaseId() { return knowledgeBaseId; }
    public void setKnowledgeBaseId(String knowledgeBaseId) { this.knowledgeBaseId = knowledgeBaseId; }

    public String getDocumentId() { return documentId; }
    public void setDocumentId(String documentId) { this.documentId = documentId; }

    public String getFaqId() { return faqId; }
    public void setFaqId(String faqId) { this.faqId = faqId; }

    public Integer getChunkIndex() { return chunkIndex; }
    public void setChunkIndex(Integer chunkIndex) { this.chunkIndex = chunkIndex; }

    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }

    public Integer getCharacterCount() { return characterCount; }
    public void setCharacterCount(Integer characterCount) { this.characterCount = characterCount; }

    public Long getTokenCount() { return tokenCount; }
    public void setTokenCount(Long tokenCount) { this.tokenCount = tokenCount; }

    public String getEmbedding() { return embedding; }
    public void setEmbedding(String embedding) { this.embedding = embedding; }

    public Integer getEmbeddingDim() { return embeddingDim; }
    public void setEmbeddingDim(Integer embeddingDim) { this.embeddingDim = embeddingDim; }

    public String getMetadataJson() { return metadataJson; }
    public void setMetadataJson(String metadataJson) { this.metadataJson = metadataJson; }

    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }

    public String getParentChunkId() { return parentChunkId; }
    public void setParentChunkId(String parentChunkId) { this.parentChunkId = parentChunkId; }

    public String getParentContent() { return parentContent; }
    public void setParentContent(String parentContent) { this.parentContent = parentContent; }

    public String getChunkType() { return chunkType; }
    public void setChunkType(String chunkType) { this.chunkType = chunkType; }

    public String getImageUrl() { return imageUrl; }
    public void setImageUrl(String imageUrl) { this.imageUrl = imageUrl; }

    public String getImageCaption() { return imageCaption; }
    public void setImageCaption(String imageCaption) { this.imageCaption = imageCaption; }

    public Integer getImageWidth() { return imageWidth; }
    public void setImageWidth(Integer imageWidth) { this.imageWidth = imageWidth; }

    /** 分块开头、结尾在 PDF 的第几页（V78，0 起）：图文关联时算出并保存；-1 为找过但没找到，空为还没算 */
    @Column(name = "page_start")
    private Integer pageStart;

    @Column(name = "page_end")
    private Integer pageEnd;

    public Integer getPageStart() { return pageStart; }
    public void setPageStart(Integer pageStart) { this.pageStart = pageStart; }
    public Integer getPageEnd() { return pageEnd; }
    public void setPageEnd(Integer pageEnd) { this.pageEnd = pageEnd; }

    public Integer getImageHeight() { return imageHeight; }
    public void setImageHeight(Integer imageHeight) { this.imageHeight = imageHeight; }

    public String getMatchedBy() { return matchedBy; }
    public void setMatchedBy(String matchedBy) { this.matchedBy = matchedBy; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
