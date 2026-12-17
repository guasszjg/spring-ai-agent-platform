package com.shimeta.repository;

import com.shimeta.model.KnowledgeQaJob;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

public interface KnowledgeQaJobRepository extends JpaRepository<KnowledgeQaJob, String> {

    List<KnowledgeQaJob> findTop20ByKnowledgeBaseIdOrderByCreatedAtDesc(String knowledgeBaseId);

    List<KnowledgeQaJob> findByDocumentIdAndStatusIn(String documentId, Collection<String> statuses);

    List<KnowledgeQaJob> findByStatusInOrderByCreatedAtAsc(Collection<String> statuses);

    /** 服务重启时把没跑完的任务标为失败 */
    @Modifying
    @Query("UPDATE KnowledgeQaJob j SET j.status = 'FAILED', j.errorMessage = :reason, j.finishedAt = :now "
            + "WHERE j.status IN ('QUEUED', 'RUNNING')")
    int failActive(@Param("reason") String reason, @Param("now") LocalDateTime now);
}
