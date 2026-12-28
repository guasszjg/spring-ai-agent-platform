package com.shimeta.repository;

import com.shimeta.model.KnowledgeFigureVector;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface KnowledgeFigureVectorRepository extends JpaRepository<KnowledgeFigureVector, String> {

    List<KnowledgeFigureVector> findByKnowledgeBaseIdAndModelFp(String knowledgeBaseId, String modelFp);

    /** 已算好向量的图：[figureId, figureSha] */
    @Query("SELECT v.figureId, v.figureSha FROM KnowledgeFigureVector v WHERE v.knowledgeBaseId = :kbId AND v.modelFp = :fp")
    List<Object[]> findDone(@Param("kbId") String kbId, @Param("fp") String fp);

    @Query("SELECT v.figureId FROM KnowledgeFigureVector v WHERE v.knowledgeBaseId = :kbId")
    List<String> findFigureIdsByKnowledgeBaseId(@Param("kbId") String kbId);

    @Modifying
    @Query("DELETE FROM KnowledgeFigureVector v WHERE v.figureId IN :ids")
    int deleteByFigureIdIn(@Param("ids") java.util.Collection<String> ids);

    @Modifying
    @Query("DELETE FROM KnowledgeFigureVector v WHERE v.knowledgeBaseId = :kbId")
    int deleteByKnowledgeBaseId(@Param("kbId") String kbId);
}
