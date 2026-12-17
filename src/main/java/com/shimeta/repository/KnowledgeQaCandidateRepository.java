package com.shimeta.repository;

import com.shimeta.model.KnowledgeQaCandidate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface KnowledgeQaCandidateRepository extends JpaRepository<KnowledgeQaCandidate, String> {

    @Query("SELECT c FROM KnowledgeQaCandidate c WHERE c.knowledgeBaseId = :kbId "
            + "AND (:status = '' OR c.status = :status) "
            + "AND (:documentId = '' OR c.documentId = :documentId) "
            + "AND (:keyword = '' OR LOWER(c.question) LIKE CONCAT('%', :keyword, '%') "
            + "OR LOWER(c.answer) LIKE CONCAT('%', :keyword, '%'))")
    Page<KnowledgeQaCandidate> search(@Param("kbId") String kbId, @Param("status") String status,
                                      @Param("documentId") String documentId, @Param("keyword") String keyword,
                                      Pageable pageable);

    long countByKnowledgeBaseIdAndStatus(String knowledgeBaseId, String status);

    List<KnowledgeQaCandidate> findByKnowledgeBaseIdAndIdIn(String knowledgeBaseId, Collection<String> ids);

    List<KnowledgeQaCandidate> findByJobId(String jobId);

    @Query("SELECT c.id FROM KnowledgeQaCandidate c WHERE c.knowledgeBaseId = :kbId AND c.status = 'PENDING' "
            + "AND (:documentId = '' OR c.documentId = :documentId) "
            + "AND (:keyword = '' OR LOWER(c.question) LIKE CONCAT('%', :keyword, '%') "
            + "OR LOWER(c.answer) LIKE CONCAT('%', :keyword, '%')) ORDER BY c.createdAt ASC")
    List<String> findPendingIds(@Param("kbId") String kbId, @Param("documentId") String documentId,
                                @Param("keyword") String keyword, Pageable pageable);

    @Query("SELECT c.question FROM KnowledgeQaCandidate c WHERE c.documentId = :documentId AND c.status <> 'REJECTED'")
    List<String> findKeptQuestionsByDocumentId(@Param("documentId") String documentId);

    void deleteByDocumentId(String documentId);
}
