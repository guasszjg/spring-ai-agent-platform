package com.shimeta.repository;

import com.shimeta.model.FaqQuestionVector;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface FaqQuestionVectorRepository extends JpaRepository<FaqQuestionVector, String> {

    List<FaqQuestionVector> findByKnowledgeBaseIdAndModelFp(String knowledgeBaseId, String modelFp);

    @Query("SELECT v.id FROM FaqQuestionVector v WHERE v.knowledgeBaseId = :kbId")
    List<String> findIdsByKnowledgeBaseId(@Param("kbId") String kbId);

    @Modifying
    @Query("DELETE FROM FaqQuestionVector v WHERE v.knowledgeBaseId = :kbId")
    void deleteByKnowledgeBaseId(@Param("kbId") String kbId);
}
