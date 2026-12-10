package com.shimeta.repository;

import com.shimeta.model.KnowledgeFaq;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface KnowledgeFaqRepository extends JpaRepository<KnowledgeFaq, String> {

    List<KnowledgeFaq> findByKnowledgeBaseId(String knowledgeBaseId);

    /** FAQ 直答：取这些知识库里启用的 FAQ，按创建时间排序（问题重复时取最早那条） */
    @Query("SELECT f FROM KnowledgeFaq f WHERE f.knowledgeBaseId IN :kbIds AND (f.enabled IS NULL OR f.enabled = true) ORDER BY f.createdAt ASC, f.id ASC")
    List<KnowledgeFaq> findEnabledByKnowledgeBaseIds(@Param("kbIds") java.util.Collection<String> kbIds);

    /** 只取 id 与问题，用于查重；按创建时间排序，重复时取最早那条。 */
    @Query("SELECT f.id, f.question FROM KnowledgeFaq f WHERE f.knowledgeBaseId = :kbId ORDER BY f.createdAt ASC, f.id ASC")
    List<Object[]> findIdAndQuestionByKnowledgeBaseId(@Param("kbId") String kbId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM KnowledgeFaq f WHERE f.id = :id")
    Optional<KnowledgeFaq> findForUpdate(@Param("id") String id);

    Page<KnowledgeFaq> findByKnowledgeBaseId(String knowledgeBaseId, Pageable pageable);

    @Query("SELECT f FROM KnowledgeFaq f WHERE f.knowledgeBaseId = :kbId AND " +
           "(:keyword IS NULL OR :keyword = '' OR LOWER(f.question) LIKE LOWER(CONCAT('%', :keyword, '%')) OR LOWER(f.answer) LIKE LOWER(CONCAT('%', :keyword, '%'))) AND " +
           "(:category IS NULL OR :category = '' OR :category = '全部' OR f.category = :category)")
    Page<KnowledgeFaq> searchFaqs(@Param("kbId") String kbId,
                                  @Param("keyword") String keyword,
                                  @Param("category") String category,
                                  Pageable pageable);

    @Query("SELECT DISTINCT f.category FROM KnowledgeFaq f WHERE f.knowledgeBaseId = :kbId AND f.category IS NOT NULL")
    List<String> findDistinctCategoriesByKnowledgeBaseId(@Param("kbId") String kbId);

    Optional<KnowledgeFaq> findByExternalDocId(String externalDocId);

    /** 导出：在列表筛选的基础上可以按索引状态过滤（例如只导出建索引失败的） */
    @Query("SELECT f FROM KnowledgeFaq f WHERE f.knowledgeBaseId = :kbId AND " +
           "(:keyword IS NULL OR :keyword = '' OR LOWER(f.question) LIKE LOWER(CONCAT('%', :keyword, '%')) OR LOWER(f.answer) LIKE LOWER(CONCAT('%', :keyword, '%'))) AND " +
           "(:category IS NULL OR :category = '' OR :category = '全部' OR f.category = :category) AND " +
           "(:indexStatus IS NULL OR :indexStatus = '' OR f.indexStatus = :indexStatus)")
    Page<KnowledgeFaq> searchForExport(@Param("kbId") String kbId,
                                       @Param("keyword") String keyword,
                                       @Param("category") String category,
                                       @Param("indexStatus") String indexStatus,
                                       Pageable pageable);

    List<KnowledgeFaq> findByKnowledgeBaseIdAndIdIn(String knowledgeBaseId, java.util.Collection<String> ids);

    @Query("SELECT f.id FROM KnowledgeFaq f WHERE f.knowledgeBaseId = :kbId AND f.indexStatus = :status ORDER BY f.createdAt ASC, f.id ASC")
    List<String> findIdsByIndexStatus(@Param("kbId") String kbId, @Param("status") String status, Pageable pageable);

    @Query("SELECT DISTINCT f.knowledgeBaseId FROM KnowledgeFaq f WHERE f.indexStatus = :status")
    List<String> findKnowledgeBaseIdsByIndexStatus(@Param("status") String status);

    long countByKnowledgeBaseIdAndIndexStatus(String knowledgeBaseId, String indexStatus);

    long countByKnowledgeBaseId(String knowledgeBaseId);

    void deleteByKnowledgeBaseId(String knowledgeBaseId);
}
