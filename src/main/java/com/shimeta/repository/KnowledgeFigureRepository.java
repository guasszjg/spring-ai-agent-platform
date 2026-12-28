package com.shimeta.repository;

import com.shimeta.model.KnowledgeFigure;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface KnowledgeFigureRepository extends JpaRepository<KnowledgeFigure, String> {

    List<KnowledgeFigure> findByDocumentIdOrderByFigureNoAsc(String documentId);

    List<KnowledgeFigure> findByKnowledgeBaseId(String knowledgeBaseId);

    /** 知识库里直接上传的图片（M2b），新的在前 */
    List<KnowledgeFigure> findByKnowledgeBaseIdAndSourceOrderByCreatedAtDesc(String knowledgeBaseId, String source);

    List<KnowledgeFigure> findByIdIn(Collection<String> ids);

    List<KnowledgeFigure> findByRecognitionStatus(String recognitionStatus);

    long countByDocumentId(String documentId);

    List<KnowledgeFigure> findByChunkDocumentId(String chunkDocumentId);

    /** 文档图片的指纹：图片数和最近更新时间。任何图片新增、删除、重新识别都会让它变化 */
    @Query("select count(f), max(f.updatedAt) from KnowledgeFigure f where f.documentId = :docId")
    List<Object[]> fingerprintByDocument(@Param("docId") String documentId);

    @Query("select f.documentId, count(f), sum(case when f.linkStatus = 'LINKED' then 1 else 0 end), "
            + "sum(case when f.recognitionStatus = 'PENDING' then 1 else 0 end), "
            + "sum(case when f.linkReview is not null and f.enabled = true and (f.linkStatus = 'LINKED' or f.linkReview = 'REMAP') then 1 else 0 end) "
            + "from KnowledgeFigure f where f.knowledgeBaseId = :kbId group by f.documentId")
    List<Object[]> countsByDocument(@Param("kbId") String knowledgeBaseId);

    @Modifying
    @Query("delete from KnowledgeFigure f where f.documentId = :docId")
    int deleteByDocumentId(@Param("docId") String documentId);
}
