package com.shimeta.repository;

import com.shimeta.model.KnowledgeCorrection;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface KnowledgeCorrectionRepository extends JpaRepository<KnowledgeCorrection, String> {

    List<KnowledgeCorrection> findByMessageIdOrderByCreatedAtDesc(String messageId);

    List<KnowledgeCorrection> findByConversationIdOrderByCreatedAtDesc(String conversationId);

    Page<KnowledgeCorrection> findByKnowledgeBaseIdAndStatusInOrderByCreatedAtDesc(String knowledgeBaseId,
                                                                                  Collection<String> statuses,
                                                                                  Pageable pageable);

    long countByKnowledgeBaseIdAndStatus(String knowledgeBaseId, String status);

    long countByAgentIdAndStatus(String agentId, String status);

    List<KnowledgeCorrection> findByMessageIdIn(Collection<String> messageIds);
}
