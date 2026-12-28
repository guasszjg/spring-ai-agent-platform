package com.shimeta.repository;

import com.shimeta.model.KnowledgeDocumentChunk;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface KnowledgeDocumentChunkRepository extends JpaRepository<KnowledgeDocumentChunk, String> {

    /** 这些图里已经建好检索切片的（图片库判断「能不能被检索到」用） */
    @Query("SELECT DISTINCT c.figureId FROM KnowledgeDocumentChunk c WHERE c.figureId IN :figureIds")
    List<String> findIndexedFigureIds(@Param("figureIds") java.util.Collection<String> figureIds);

    /** 只取计算关键词分数要用的字段，不加载向量 */
    interface ChunkText {
        String getId();
        String getContent();
        String getContextTitle();
    }

    @Query("SELECT c.id AS id, c.content AS content, c.contextTitle AS contextTitle FROM KnowledgeDocumentChunk c "
            + "WHERE c.knowledgeBaseId = :knowledgeBaseId AND c.enabled = TRUE")
    List<ChunkText> findTextByKnowledgeBaseId(@Param("knowledgeBaseId") String knowledgeBaseId);

    /** 知识库启用切片的概况：任何切片新增、删除、启停或内容变化都会让它变化，BM25 索引据此判断要不要重建 */
    interface ChunkFingerprint {
        Long getCount();
        Long getTotalLength();
        String getMinId();
        String getMaxId();
    }

    @Query("SELECT COUNT(c) AS count, COALESCE(SUM(LENGTH(c.content) + COALESCE(LENGTH(c.contextTitle), 0)), 0) AS totalLength, "
            + "MIN(c.id) AS minId, MAX(c.id) AS maxId FROM KnowledgeDocumentChunk c "
            + "WHERE c.knowledgeBaseId = :knowledgeBaseId AND c.enabled = TRUE")
    ChunkFingerprint fingerprintByKnowledgeBaseId(@Param("knowledgeBaseId") String knowledgeBaseId);

    List<KnowledgeDocumentChunk> findByKnowledgeBaseIdAndEnabledTrueOrderByChunkIndexAsc(String knowledgeBaseId);

    List<KnowledgeDocumentChunk> findByDocumentIdOrderByChunkIndexAsc(String documentId);

    List<KnowledgeDocumentChunk> findByFaqId(String faqId);

    @Modifying
    @Query("DELETE FROM KnowledgeDocumentChunk c WHERE c.documentId = :documentId")
    void deleteByDocumentId(@Param("documentId") String documentId);

    @Modifying
    @Query("DELETE FROM KnowledgeDocumentChunk c WHERE c.faqId = :faqId")
    void deleteByFaqId(@Param("faqId") String faqId);

    /** FAQ 批量启用 / 停用：只改切片的启用状态，不重新向量化 */
    @Modifying
    @Query("UPDATE KnowledgeDocumentChunk c SET c.enabled = :enabled WHERE c.faqId = :faqId")
    int updateEnabledByFaqId(@Param("faqId") String faqId, @Param("enabled") boolean enabled);

    @Modifying
    @Query("DELETE FROM KnowledgeDocumentChunk c WHERE c.knowledgeBaseId = :knowledgeBaseId")
    void deleteByKnowledgeBaseId(@Param("knowledgeBaseId") String knowledgeBaseId);

    long countByKnowledgeBaseId(String knowledgeBaseId);

    long countByKnowledgeBaseIdAndEnabledTrue(String knowledgeBaseId);

    long countByDocumentId(String documentId);

    /** 补充索引项 */
    List<KnowledgeDocumentChunk> findByIndexDocumentId(String indexDocumentId);

    @org.springframework.data.jpa.repository.Modifying
    @Query("DELETE FROM KnowledgeDocumentChunk c WHERE c.indexDocumentId = :documentId")
    int deleteByIndexDocumentId(@Param("documentId") String documentId);

    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE KnowledgeDocumentChunk c SET c.enabled = :enabled WHERE c.indexSourceId = :sourceId")
    int updateEnabledByIndexSourceId(@Param("sourceId") String sourceId, @Param("enabled") boolean enabled);

    /** 文档详情：切片列表不加载向量 */
    interface ChunkRow {
        String getId();
        Integer getChunkIndex();
        String getContent();
        String getContextTitle();
        String getParentChunkId();
        Integer getParentLength();
        String getChunkType();
        Integer getCharacterCount();
        Boolean getEnabled();
    }

    @Query("SELECT c.id AS id, c.chunkIndex AS chunkIndex, c.content AS content, c.contextTitle AS contextTitle, "
            + "c.parentChunkId AS parentChunkId, LENGTH(c.parentContent) AS parentLength, c.chunkType AS chunkType, "
            + "c.characterCount AS characterCount, c.enabled AS enabled FROM KnowledgeDocumentChunk c "
            + "WHERE c.documentId = :documentId ORDER BY c.chunkIndex ASC")
    List<ChunkRow> findRowsByDocumentId(@Param("documentId") String documentId);

    /** 分块页码范围（V79） */
    interface PageRow {
        String getId();
        Integer getPageStart();
        Integer getPageEnd();
        /** 图片派生切片、补充索引项的来源图片；正文分块为空 */
        String getFigureId();
    }

    @Query("SELECT c.id AS id, c.pageStart AS pageStart, c.pageEnd AS pageEnd, c.figureId AS figureId FROM KnowledgeDocumentChunk c "
            + "WHERE c.documentId = :documentId")
    List<PageRow> findPagesByDocumentId(@Param("documentId") String documentId);

    @Modifying
    @Query("UPDATE KnowledgeDocumentChunk c SET c.pageStart = :pageStart, c.pageEnd = :pageEnd WHERE c.id = :id")
    int updatePages(@Param("id") String id, @Param("pageStart") Integer pageStart, @Param("pageEnd") Integer pageEnd);

    /** 一批文档各自的切片数：documentId → 数量 */
    interface DocumentChunkCount {
        String getDocumentId();
        Long getTotal();
        Long getEnabledTotal();
    }

    @Query("SELECT c.documentId AS documentId, COUNT(c) AS total, "
            + "SUM(CASE WHEN c.enabled = TRUE THEN 1 ELSE 0 END) AS enabledTotal FROM KnowledgeDocumentChunk c "
            + "WHERE c.documentId IN :documentIds GROUP BY c.documentId")
    List<DocumentChunkCount> countByDocumentIds(@Param("documentIds") java.util.Collection<String> documentIds);

    /** 问答对提取：按父块取原文（启用的切片），不加载向量 */
    interface UnitRow {
        Integer getChunkIndex();
        String getParentChunkId();
        String getParentContent();
        String getContent();
        String getContextTitle();
    }

    @Query("SELECT c.chunkIndex AS chunkIndex, c.parentChunkId AS parentChunkId, c.parentContent AS parentContent, "
            + "c.content AS content, c.contextTitle AS contextTitle FROM KnowledgeDocumentChunk c "
            + "WHERE c.documentId = :documentId AND c.enabled = TRUE ORDER BY c.chunkIndex ASC")
    List<UnitRow> findUnitRowsByDocumentId(@Param("documentId") String documentId);

    @Modifying
    @Query("UPDATE KnowledgeDocumentChunk c SET c.enabled = :enabled WHERE c.id = :id AND c.documentId = :documentId")
    int updateEnabledById(@Param("id") String id, @Param("documentId") String documentId, @Param("enabled") boolean enabled);

    // ==================== 图文知识库（V75） ====================

    /** 图片派生切片和图片描述索引项 */
    @Modifying
    @Query("DELETE FROM KnowledgeDocumentChunk c WHERE c.figureId IN :figureIds")
    int deleteByFigureIdIn(@Param("figureIds") java.util.Collection<String> figureIds);

    long countByKnowledgeBaseIdAndFigureIdIsNotNull(String knowledgeBaseId);

    /** 同一父块下的切片 ID（图片关联在某个子切片上，命中同一父块的其他子切片也带图） */
    interface ParentRow {
        String getId();
        String getParentChunkId();
    }

    @Query("SELECT c.id AS id, c.parentChunkId AS parentChunkId FROM KnowledgeDocumentChunk c "
            + "WHERE c.parentChunkId IN :parentIds")
    List<ParentRow> findIdsByParentChunkIdIn(@Param("parentIds") java.util.Collection<String> parentIds);

    /** 文档图片列表：关联切片的预览 */
    @Query("SELECT c.id AS id, c.chunkIndex AS chunkIndex, c.content AS content, c.contextTitle AS contextTitle, "
            + "c.parentChunkId AS parentChunkId, LENGTH(c.parentContent) AS parentLength, c.chunkType AS chunkType, "
            + "c.characterCount AS characterCount, c.enabled AS enabled FROM KnowledgeDocumentChunk c "
            + "WHERE c.id IN :ids")
    List<ChunkRow> findRowsByIdIn(@Param("ids") java.util.Collection<String> ids);
}
