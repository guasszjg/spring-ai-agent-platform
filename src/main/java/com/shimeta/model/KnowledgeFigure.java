package com.shimeta.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 图文知识库：文档里的一张内嵌图片（V75）。图片文件放在对象存储，不进数据库、向量和聊天记录。
 * 关联到切片看 {@link KnowledgeChunkFigure}；document_id 是平台文档 ID，chunk_document_id 是切片上的文档 ID。
 */
@Entity
@Table(name = "knowledge_figures")
public class KnowledgeFigure {

    /** 识别状态 */
    public static final String REC_NONE = "NONE";
    public static final String REC_PENDING = "PENDING";
    public static final String REC_TEXT = "TEXT";
    public static final String REC_NO_TEXT = "NO_TEXT";
    public static final String REC_FAILED = "FAILED";
    public static final String REC_SKIPPED = "SKIPPED";

    /** 关联状态 */
    public static final String LINK_PENDING = "PENDING";
    public static final String LINK_LINKED = "LINKED";
    public static final String LINK_NO_RECOGNIZER = "NO_CAPTION_NO_RECOGNIZER";
    public static final String LINK_NO_TEXT = "NO_TEXT";
    public static final String LINK_NO_MATCH = "NO_MATCH";
    public static final String LINK_SKIPPED_LIMIT = "SKIPPED_LIMIT";
    public static final String LINK_FAILED = "FAILED";
    /** 知识库里直接上传的图片（M2b）：不关联文档切片，自己就是一条知识 */
    public static final String LINK_STANDALONE = "STANDALONE";
    public static final String SOURCE_DOCUMENT = "DOCUMENT";
    public static final String SOURCE_UPLOAD = "UPLOAD";
    /** 图片库里每张图对应的文档记录：外部文档 ID 的前缀、解析方式 */
    public static final String IMAGE_ITEM_DOC_PREFIX = "img-";
    public static final String IMAGE_ITEM_PARSER = "IMAGE_ITEM";

    public static boolean isImageItemDoc(String externalDocId) {
        return externalDocId != null && externalDocId.startsWith(IMAGE_ITEM_DOC_PREFIX);
    }

    /** 管理员取消了全部关联：以后不再自动关联 */
    public static final String LINK_MANUAL_NONE = "MANUAL_NONE";

    @Id
    @Column(length = 64)
    private String id;

    @Column(name = "knowledge_base_id", nullable = false, length = 64)
    private String knowledgeBaseId;

    @Column(name = "document_id", nullable = false, length = 64)
    private String documentId;

    @Column(name = "chunk_document_id", length = 64)
    private String chunkDocumentId;

    @Column(name = "figure_no", nullable = false)
    private Integer figureNo = 0;

    @JsonIgnore
    @Column(name = "object_key", nullable = false, length = 500)
    private String objectKey;

    @JsonIgnore
    @Column(name = "thumbnail_key", length = 500)
    private String thumbnailKey;

    @Column(nullable = false, length = 64)
    private String sha256;

    @Column(name = "mime_type", length = 64)
    private String mimeType;

    private Integer width;
    private Integer height;

    @Column(name = "size_bytes")
    private Long sizeBytes;

    /** PDF 页码，0 起；Word 为空 */
    @Column(name = "page_index")
    private Integer pageIndex;

    @Column(name = "section_title", length = 300)
    private String sectionTitle;

    @Column(length = 500)
    private String caption;

    /** 管理员改过图注：重建时保留 */
    @Column(name = "caption_edited", nullable = false)
    private Boolean captionEdited = false;

    @Column(name = "recognized_text", columnDefinition = "TEXT")
    private String recognizedText;

    @Column(columnDefinition = "TEXT")
    private String description;

    /** OCR / VLM */
    @Column(length = 16)
    private String recognizer;

    @Column(name = "recognizer_model", length = 200)
    private String recognizerModel;

    @Column(name = "prompt_version", length = 16)
    private String promptVersion;

    @Column(name = "recognition_status", nullable = false, length = 16)
    private String recognitionStatus = REC_NONE;

    @Column(name = "link_status", nullable = false, length = 32)
    private String linkStatus = LINK_PENDING;

    @Column(name = "error_message", length = 500)
    private String errorMessage;

    @Column(nullable = false)
    private Boolean enabled = true;

    /** DOCUMENT：文档内嵌图片；UPLOAD：知识库里直接上传的图片 */
    @Column(nullable = false, length = 16)
    private String source = SOURCE_DOCUMENT;

    @Column(name = "description_edited", nullable = false)
    private Boolean descriptionEdited = false;

    /** 在页面上的上下边（从页顶算起，0～1）；Word 为空 */
    @Column(name = "pos_top")
    private Double posTop;

    @Column(name = "pos_bottom")
    private Double posBottom;

    /** 图片紧前、紧后的正文（去空白，各最多 80 字），按位置关联用 */
    @Column(name = "anchor_before", length = 200)
    private String anchorBefore;

    @Column(name = "anchor_after", length = 200)
    private String anchorAfter;

    /** 待确认原因（V78）：NO_BEFORE / SPLIT；空为不用确认。人工关联或取消后清空 */
    @Column(name = "link_review", length = 16)
    private String linkReview;

    /** 关联依据（V78，JSON）：规则、候选分块（来源、分数）、没采用的原因 */
    @Column(name = "link_evidence", columnDefinition = "TEXT")
    private String linkEvidence;

    /** 最近一次人工决定（确认、改挂、取消关联）的操作人和时间（V80） */
    @Column(name = "decided_by", length = 64)
    private String decidedBy;

    @Column(name = "decided_at")
    private LocalDateTime decidedAt;

    public String getDecidedBy() { return decidedBy; }
    public void setDecidedBy(String decidedBy) { this.decidedBy = decidedBy; }
    public LocalDateTime getDecidedAt() { return decidedAt; }
    public void setDecidedAt(LocalDateTime decidedAt) { this.decidedAt = decidedAt; }

    public String getLinkReview() { return linkReview; }
    public void setLinkReview(String linkReview) { this.linkReview = linkReview; }
    public String getLinkEvidence() { return linkEvidence; }
    public void setLinkEvidence(String linkEvidence) { this.linkEvidence = linkEvidence; }

    public Double getPosTop() { return posTop; }
    public void setPosTop(Double posTop) { this.posTop = posTop; }
    public Double getPosBottom() { return posBottom; }
    public void setPosBottom(Double posBottom) { this.posBottom = posBottom; }
    public String getAnchorBefore() { return anchorBefore; }
    public void setAnchorBefore(String anchorBefore) { this.anchorBefore = anchorBefore; }
    public String getAnchorAfter() { return anchorAfter; }
    public void setAnchorAfter(String anchorAfter) { this.anchorAfter = anchorAfter; }

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    @PrePersist
    public void prePersist() {
        if (id == null || id.isBlank()) {
            id = "fig-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        }
        createdAt = LocalDateTime.now();
        updatedAt = createdAt;
    }

    @PreUpdate
    public void preUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getKnowledgeBaseId() { return knowledgeBaseId; }
    public void setKnowledgeBaseId(String knowledgeBaseId) { this.knowledgeBaseId = knowledgeBaseId; }
    public String getDocumentId() { return documentId; }
    public void setDocumentId(String documentId) { this.documentId = documentId; }
    public String getChunkDocumentId() { return chunkDocumentId; }
    public void setChunkDocumentId(String chunkDocumentId) { this.chunkDocumentId = chunkDocumentId; }
    public Integer getFigureNo() { return figureNo; }
    public void setFigureNo(Integer figureNo) { this.figureNo = figureNo; }
    public String getObjectKey() { return objectKey; }
    public void setObjectKey(String objectKey) { this.objectKey = objectKey; }
    public String getThumbnailKey() { return thumbnailKey; }
    public void setThumbnailKey(String thumbnailKey) { this.thumbnailKey = thumbnailKey; }
    public String getSha256() { return sha256; }
    public void setSha256(String sha256) { this.sha256 = sha256; }
    public String getMimeType() { return mimeType; }
    public void setMimeType(String mimeType) { this.mimeType = mimeType; }
    public Integer getWidth() { return width; }
    public void setWidth(Integer width) { this.width = width; }
    public Integer getHeight() { return height; }
    public void setHeight(Integer height) { this.height = height; }
    public Long getSizeBytes() { return sizeBytes; }
    public void setSizeBytes(Long sizeBytes) { this.sizeBytes = sizeBytes; }
    public Integer getPageIndex() { return pageIndex; }
    public void setPageIndex(Integer pageIndex) { this.pageIndex = pageIndex; }
    public String getSectionTitle() { return sectionTitle; }
    public void setSectionTitle(String sectionTitle) { this.sectionTitle = sectionTitle; }
    public String getCaption() { return caption; }
    public void setCaption(String caption) { this.caption = caption; }
    public Boolean getCaptionEdited() { return captionEdited; }
    public void setCaptionEdited(Boolean captionEdited) { this.captionEdited = captionEdited; }
    public String getRecognizedText() { return recognizedText; }
    public void setRecognizedText(String recognizedText) { this.recognizedText = recognizedText; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getRecognizer() { return recognizer; }
    public void setRecognizer(String recognizer) { this.recognizer = recognizer; }
    public String getRecognizerModel() { return recognizerModel; }
    public void setRecognizerModel(String recognizerModel) { this.recognizerModel = recognizerModel; }
    public String getPromptVersion() { return promptVersion; }
    public void setPromptVersion(String promptVersion) { this.promptVersion = promptVersion; }
    public String getRecognitionStatus() { return recognitionStatus; }
    public void setRecognitionStatus(String recognitionStatus) { this.recognitionStatus = recognitionStatus; }
    public String getLinkStatus() { return linkStatus; }
    public void setLinkStatus(String linkStatus) { this.linkStatus = linkStatus; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public Boolean getDescriptionEdited() { return descriptionEdited; }
    public void setDescriptionEdited(Boolean descriptionEdited) { this.descriptionEdited = descriptionEdited; }
    public boolean standalone() { return SOURCE_UPLOAD.equals(source); }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
