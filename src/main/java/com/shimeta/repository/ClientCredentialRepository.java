package com.shimeta.repository;

import com.shimeta.model.ClientCredential;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface ClientCredentialRepository extends JpaRepository<ClientCredential, String> {

    /** 原子占用一次对话次数：没设上限，或已用次数小于上限时加 1；返回 0 表示次数已用完 */
    @Modifying
    @Query(value = "UPDATE client_credentials SET chat_calls_used = chat_calls_used + 1 "
            + "WHERE id = :id AND (chat_call_limit IS NULL OR chat_calls_used < chat_call_limit)", nativeQuery = true)
    int reserveChatCall(@Param("id") String id);

    /** 对话没有拿到回答（模型失败等）时退还占用的次数 */
    @Modifying
    @Query(value = "UPDATE client_credentials SET chat_calls_used = chat_calls_used - 1 "
            + "WHERE id = :id AND chat_calls_used > 0", nativeQuery = true)
    int releaseChatCall(@Param("id") String id);

    @Modifying
    @Query(value = "UPDATE client_credentials SET chat_calls_used = 0, chat_calls_reset_at = :at WHERE id = :id", nativeQuery = true)
    int resetChatCalls(@Param("id") String id, @Param("at") LocalDateTime at);

    List<ClientCredential> findByOwnerIdOrderByUpdatedAtDesc(String ownerId);
    List<ClientCredential> findAllByOrderByUpdatedAtDesc();
    Optional<ClientCredential> findByOwnerIdAndClientTypeAndClientIdHash(String ownerId, String clientType, String clientIdHash);
    long countByStatus(String status);
    long countByOwnerIdAndStatus(String ownerId, String status);
}
