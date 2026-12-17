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
            + "AND (:status IS NULL OR c.status = :status) "
            + "AND (:documentId IS NULL OR c.documentId = :documentId) "
            + "AND (:keyword IS NULL OR LOWER(c.question) LIKE LOWER(CONCAT('%', :keyword, '%')) "
            + "OR LOWER(c.answer) LIKE LOWER(CONCAT('%', :keyword, '%')))")
    Page<KnowledgeQaCandidate> search(@Param("kbId") String kbId, @Param("status") String status,
                                      @Param("documentId") String documentId, @Param("keyword") String keyword,
                                      Pageable pageable);

    long countByKnowledgeBaseIdAndStatus(String knowledgeBaseId, String status);

    List<KnowledgeQaCandidate> findByKnowledgeBaseIdAndIdIn(String knowledgeBaseId, Collection<String> ids);

    List<KnowledgeQaCandidate> findByJobId(String jobId);

    void deleteByDocumentId(String documentId);
}
