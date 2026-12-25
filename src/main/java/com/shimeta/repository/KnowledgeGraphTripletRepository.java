package com.shimeta.repository;

import com.shimeta.model.KnowledgeGraphTriplet;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.util.List;

@Repository
public interface KnowledgeGraphTripletRepository extends JpaRepository<KnowledgeGraphTriplet, String> {

    List<KnowledgeGraphTriplet> findByKnowledgeBaseId(String knowledgeBaseId);

    /** 图谱列表分页：kw 是已转小写并带 % 的模式，不搜索时传 "%" */
    @Query("SELECT t FROM KnowledgeGraphTriplet t WHERE t.knowledgeBaseId = :kbId AND (LOWER(t.sourceEntity) LIKE :kw"
            + " OR LOWER(t.targetEntity) LIKE :kw OR LOWER(t.relation) LIKE :kw) ORDER BY t.sourceEntity, t.relation, t.targetEntity")
    Page<KnowledgeGraphTriplet> pageByKeyword(@Param("kbId") String kbId, @Param("kw") String kw, Pageable pageable);

    @Query(value = "SELECT COUNT(*) FROM (SELECT source_entity FROM knowledge_graph_triplets WHERE knowledge_base_id = :kbId"
            + " UNION SELECT target_entity FROM knowledge_graph_triplets WHERE knowledge_base_id = :kbId) e", nativeQuery = true)
    long countEntities(@Param("kbId") String kbId);

    List<KnowledgeGraphTriplet> findByKnowledgeBaseIdAndSourceEntityOrKnowledgeBaseIdAndTargetEntity(
            String knowledgeBaseId1, String sourceEntity, String knowledgeBaseId2, String targetEntity);

    @Query("SELECT t FROM KnowledgeGraphTriplet t WHERE t.knowledgeBaseId = :kbId AND " +
           "(LOWER(t.sourceEntity) LIKE LOWER(CONCAT('%', :kw, '%')) OR LOWER(t.targetEntity) LIKE LOWER(CONCAT('%', :kw, '%')))")
    List<KnowledgeGraphTriplet> searchByEntityKeyword(@Param("kbId") String kbId, @Param("kw") String kw);

    @Modifying
    @Query("DELETE FROM KnowledgeGraphTriplet t WHERE t.knowledgeBaseId = :kbId")
    void deleteByKnowledgeBaseId(@Param("kbId") String kbId);

    long countByKnowledgeBaseId(String knowledgeBaseId);
}
