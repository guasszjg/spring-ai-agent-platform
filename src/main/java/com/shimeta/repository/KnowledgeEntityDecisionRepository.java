package com.shimeta.repository;

import com.shimeta.model.KnowledgeEntityDecision;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface KnowledgeEntityDecisionRepository extends JpaRepository<KnowledgeEntityDecision, String> {

    List<KnowledgeEntityDecision> findByKnowledgeBaseId(String knowledgeBaseId);

    Optional<KnowledgeEntityDecision> findByKnowledgeBaseIdAndEntityKey(String knowledgeBaseId, String entityKey);

    @Modifying
    @Query("DELETE FROM KnowledgeEntityDecision d WHERE d.knowledgeBaseId = :kbId")
    int deleteByKnowledgeBaseId(@Param("kbId") String knowledgeBaseId);
}
