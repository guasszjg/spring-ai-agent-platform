package com.shimeta.repository;

import com.shimeta.model.KnowledgeGenCandidate;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface KnowledgeGenCandidateRepository extends JpaRepository<KnowledgeGenCandidate, String> {

    /** 有某状态候选的目标（FAQ），按 ID 排序分页；审核页按 FAQ 分组显示 */
    @Query("SELECT DISTINCT c.targetId FROM KnowledgeGenCandidate c WHERE c.knowledgeBaseId = :kb AND c.kind = :kind AND c.status = :status ORDER BY c.targetId")
    List<String> findTargetIds(@Param("kb") String kb, @Param("kind") String kind, @Param("status") String status, Pageable pageable);

    @Query("SELECT COUNT(DISTINCT c.targetId) FROM KnowledgeGenCandidate c WHERE c.knowledgeBaseId = :kb AND c.kind = :kind AND c.status = :status")
    long countTargets(@Param("kb") String kb, @Param("kind") String kind, @Param("status") String status);

    long countByKnowledgeBaseIdAndKindAndStatus(String knowledgeBaseId, String kind, String status);

    List<KnowledgeGenCandidate> findByKnowledgeBaseIdAndKindAndTargetIdIn(String knowledgeBaseId, String kind, Collection<String> targetIds);

    List<KnowledgeGenCandidate> findByKnowledgeBaseIdAndKindAndStatus(String knowledgeBaseId, String kind, String status);

    @Query("SELECT c.strictKey FROM KnowledgeGenCandidate c WHERE c.knowledgeBaseId = :kb AND c.kind = :kind AND c.targetId = :target")
    List<String> findStrictKeys(@Param("kb") String kb, @Param("kind") String kind, @Param("target") String target);
}
