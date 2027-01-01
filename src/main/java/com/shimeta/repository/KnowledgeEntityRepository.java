package com.shimeta.repository;

import com.shimeta.model.KnowledgeEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface KnowledgeEntityRepository extends JpaRepository<KnowledgeEntity, String> {

    List<KnowledgeEntity> findByKnowledgeBaseIdOrderByNameAsc(String knowledgeBaseId);

    List<KnowledgeEntity> findByKnowledgeBaseIdIn(Collection<String> knowledgeBaseIds);

    List<KnowledgeEntity> findByDocumentId(String documentId);

    long countByKnowledgeBaseId(String knowledgeBaseId);

    /** 升级前提取的条目还没有别名 */
    List<KnowledgeEntity> findByAliasesIsNull();

    @Modifying
    @Query("DELETE FROM KnowledgeEntity e WHERE e.documentId = :docId")
    int deleteByDocumentId(@Param("docId") String documentId);

    @Modifying
    @Query("DELETE FROM KnowledgeEntity e WHERE e.knowledgeBaseId = :kbId")
    int deleteByKnowledgeBaseId(@Param("kbId") String knowledgeBaseId);
}
