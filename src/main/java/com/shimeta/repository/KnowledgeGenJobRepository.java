package com.shimeta.repository;

import com.shimeta.model.KnowledgeGenJob;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface KnowledgeGenJobRepository extends JpaRepository<KnowledgeGenJob, String> {

    List<KnowledgeGenJob> findTop20ByKnowledgeBaseIdAndKindOrderByCreatedAtDesc(String knowledgeBaseId, String kind);

    List<KnowledgeGenJob> findByKnowledgeBaseIdAndKindAndStatusIn(String knowledgeBaseId, String kind, Collection<String> statuses);

    List<KnowledgeGenJob> findByStatusIn(Collection<String> statuses);
}
