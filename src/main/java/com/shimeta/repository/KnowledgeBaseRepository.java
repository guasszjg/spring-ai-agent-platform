package com.shimeta.repository;

import com.shimeta.model.KnowledgeBase;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface KnowledgeBaseRepository extends JpaRepository<KnowledgeBase, String> {

    Optional<KnowledgeBase> findByExternalDatasetId(String externalDatasetId);

    /** 行锁：同一知识库的 FAQ 批量导入串行执行，避免并发导入时查重失效 */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT k FROM KnowledgeBase k WHERE k.id = :id")
    Optional<KnowledgeBase> findForUpdate(@Param("id") String id);

    List<KnowledgeBase> findByProvider(String provider);

    @Modifying
    @Query("UPDATE KnowledgeBase k SET k.embeddingModel = :model, k.embeddingProvider = :provider WHERE k.id = :id")
    int updateEmbeddingMetadata(@Param("id") String id, @Param("model") String model,
                                @Param("provider") String provider);

    @Query("SELECT k FROM KnowledgeBase k WHERE (:keyword IS NULL OR :keyword = '' OR " +
           "LOWER(k.name) LIKE LOWER(CONCAT('%', :keyword, '%')) OR " +
           "LOWER(k.description) LIKE LOWER(CONCAT('%', :keyword, '%'))) AND " +
           "(:provider IS NULL OR :provider = '' OR k.provider = :provider)")
    Page<KnowledgeBase> searchKnowledgeBases(@Param("keyword") String keyword,
                                            @Param("provider") String provider,
                                            Pageable pageable);

    @Query("SELECT k FROM KnowledgeBase k WHERE (:keyword IS NULL OR :keyword = '' OR " +
           "LOWER(k.name) LIKE LOWER(CONCAT('%', :keyword, '%')) OR " +
           "LOWER(k.description) LIKE LOWER(CONCAT('%', :keyword, '%'))) AND " +
           "(:provider IS NULL OR :provider = '' OR k.provider = :provider) AND " +
           "(:isSuperAdmin = true OR k.isSystem = true OR (k.ownerId IS NOT NULL AND k.ownerId = :ownerId))")
    Page<KnowledgeBase> searchKnowledgeBasesAccessible(@Param("keyword") String keyword,
                                                      @Param("provider") String provider,
                                                      @Param("isSuperAdmin") boolean isSuperAdmin,
                                                      @Param("ownerId") String ownerId,
                                                      Pageable pageable);
}
