package com.shimeta.model;

/**
 * 回答附带的参考资料（随回答单独返回，不交给模型）。
 * type：KNOWLEDGE_FIGURE（图文知识库里检索到的文档原图）。FAQ 附图仍放在 images 里。
 * url / thumbnailUrl 是带签名和有效期的地址。
 */
public record ChatAttachment(String type, String figureId, String knowledgeBaseId, String documentId,
                             String documentName, Integer pageNumber, String sectionTitle, String caption,
                             String relationType, String url, String thumbnailUrl, Integer width, Integer height) {

    public static final String KNOWLEDGE_FIGURE = "KNOWLEDGE_FIGURE";

    public ChatAttachment withUrls(String url, String thumbnailUrl) {
        return new ChatAttachment(type, figureId, knowledgeBaseId, documentId, documentName, pageNumber, sectionTitle,
                caption, relationType, url, thumbnailUrl, width, height);
    }
}
