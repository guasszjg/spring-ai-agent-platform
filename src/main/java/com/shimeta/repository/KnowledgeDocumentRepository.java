package com.shimeta.repository;

import com.shimeta.model.KnowledgeDocument;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface KnowledgeDocumentRepository extends JpaRepository<KnowledgeDocument, String> {

    /** 只改取图统计，不碰索引状态等其他字段 */
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE KnowledgeDocument d SET d.figureSkipStats = :stats WHERE d.id = :id")
    int updateFigureSkipStats(@Param("id") String id, @Param("stats") String stats);

    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE KnowledgeDocument d SET d.figureStats = :stats WHERE d.id = :id")
    int updateFigureStats(@Param("id") String id, @Param("stats") String stats);

    List<KnowledgeDocument> findByKnowledgeBaseId(String knowledgeBaseId);

    Page<KnowledgeDocument> findByKnowledgeBaseId(String knowledgeBaseId, Pageable pageable);

    @Query("SELECT d FROM KnowledgeDocument d WHERE d.knowledgeBaseId = :kbId AND " +
           "(:keyword IS NULL OR :keyword = '' OR LOWER(d.name) LIKE LOWER(CONCAT('%', :keyword, '%'))) AND " +
           "(:status IS NULL OR :status = '' OR d.indexingStatus = :status)")
    Page<KnowledgeDocument> searchDocuments(@Param("kbId") String kbId,
                                            @Param("keyword") String keyword,
                                            @Param("status") String status,
                                            Pageable pageable);

    Optional<KnowledgeDocument> findByExternalDocId(String externalDocId);

    List<KnowledgeDocument> findByIndexingStatusIn(Collection<String> statuses);

    long countByKnowledgeBaseId(String knowledgeBaseId);

    void deleteByKnowledgeBaseId(String knowledgeBaseId);
}
