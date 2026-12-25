package com.shimeta.repository;

import com.shimeta.model.KnowledgeChunkFigure;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface KnowledgeChunkFigureRepository extends JpaRepository<KnowledgeChunkFigure, String> {

    List<KnowledgeChunkFigure> findByChunkIdIn(Collection<String> chunkIds);

    List<KnowledgeChunkFigure> findByFigureIdIn(Collection<String> figureIds);

    @Modifying
    @Query("delete from KnowledgeChunkFigure l where l.figureId in :figureIds")
    int deleteByFigureIdIn(@Param("figureIds") Collection<String> figureIds);

    @Modifying
    @Query("delete from KnowledgeChunkFigure l where l.figureId = :figureId and l.relationType <> 'MANUAL'")
    int deleteAutoLinks(@Param("figureId") String figureId);

    @Modifying
    @Query("delete from KnowledgeChunkFigure l where l.figureId = :figureId and l.relationType = 'MANUAL'")
    int deleteManualLinks(@Param("figureId") String figureId);
}
