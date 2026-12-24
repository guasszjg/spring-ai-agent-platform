package com.shimeta.repository;

import com.shimeta.model.KnowledgeFaqAlias;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface KnowledgeFaqAliasRepository extends JpaRepository<KnowledgeFaqAlias, String> {

    List<KnowledgeFaqAlias> findByFaqIdOrderByCreatedAtAscIdAsc(String faqId);

    List<KnowledgeFaqAlias> findByFaqIdIn(Collection<String> faqIds);

    List<KnowledgeFaqAlias> findByKnowledgeBaseId(String knowledgeBaseId);

    /** FAQ 直答：取这些知识库里已生效的别名 */
    @Query("SELECT a FROM KnowledgeFaqAlias a WHERE a.knowledgeBaseId IN :kbIds AND a.status = 'ACTIVE' ORDER BY a.createdAt ASC, a.id ASC")
    List<KnowledgeFaqAlias> findActiveByKnowledgeBaseIds(@Param("kbIds") Collection<String> kbIds);

    long countByKnowledgeBaseId(String knowledgeBaseId);

    @Modifying
    @Query("DELETE FROM KnowledgeFaqAlias a WHERE a.faqId = :faqId")
    void deleteByFaqId(@Param("faqId") String faqId);

    @Modifying
    @Query("DELETE FROM KnowledgeFaqAlias a WHERE a.knowledgeBaseId = :kbId")
    void deleteByKnowledgeBaseId(@Param("kbId") String kbId);
}
