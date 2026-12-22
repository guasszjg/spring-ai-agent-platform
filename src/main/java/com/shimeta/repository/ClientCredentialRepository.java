package com.shimeta.repository;

import com.shimeta.model.ClientCredential;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface ClientCredentialRepository extends JpaRepository<ClientCredential, String>, JpaSpecificationExecutor<ClientCredential> {

    /**
     * 原子占用一次对话次数：总次数和当天次数都没用完时，两个计数各加 1；返回 0 表示有一个已用完。
     * 计数日期不是 :today 时当天次数视为 0，这次从 1 开始（每日自动重置）
     */
    @Modifying
    @Query(value = "UPDATE client_credentials SET chat_calls_used = chat_calls_used + 1, "
            + "chat_daily_used = CASE WHEN chat_daily_date = :today THEN chat_daily_used + 1 ELSE 1 END, "
            + "chat_daily_date = :today "
            + "WHERE id = :id AND (chat_call_limit IS NULL OR chat_calls_used < chat_call_limit) "
            + "AND (chat_daily_limit IS NULL OR chat_daily_date IS NULL OR chat_daily_date <> :today "
            + "OR chat_daily_used < chat_daily_limit)", nativeQuery = true)
    int reserveChatCall(@Param("id") String id, @Param("today") LocalDate today);

    /** 对话没有拿到回答（模型失败等）时退还占用的次数；当天次数只在还是占用那天时退还 */
    @Modifying
    @Query(value = "UPDATE client_credentials SET chat_calls_used = GREATEST(chat_calls_used - 1, 0), "
            + "chat_daily_used = CASE WHEN chat_daily_date = :day THEN GREATEST(chat_daily_used - 1, 0) ELSE chat_daily_used END "
            + "WHERE id = :id", nativeQuery = true)
    int releaseChatCall(@Param("id") String id, @Param("day") LocalDate day);

    @Modifying
    @Query(value = "UPDATE client_credentials SET chat_daily_used = 0 WHERE id = :id", nativeQuery = true)
    int resetDailyChatCalls(@Param("id") String id);

    /** 原子占用一次联网搜索：总次数和当天次数都没用完时各加 1；返回 0 表示有一个已用完。写法与 reserveChatCall 相同 */
    @Modifying
    @Query(value = "UPDATE client_credentials SET web_search_used = web_search_used + 1, "
            + "web_search_daily_used = CASE WHEN web_search_daily_date = :today THEN web_search_daily_used + 1 ELSE 1 END, "
            + "web_search_daily_date = :today "
            + "WHERE id = :id AND (web_search_limit IS NULL OR web_search_used < web_search_limit) "
            + "AND (web_search_daily_limit IS NULL OR web_search_daily_date IS NULL OR web_search_daily_date <> :today "
            + "OR web_search_daily_used < web_search_daily_limit)", nativeQuery = true)
    int reserveWebSearch(@Param("id") String id, @Param("today") LocalDate today);

    /** 联网搜索没有产生费用（失败、缺 Key、模拟通道）时退还；当天次数只在还是占用那天时退还 */
    @Modifying
    @Query(value = "UPDATE client_credentials SET web_search_used = GREATEST(web_search_used - 1, 0), "
            + "web_search_daily_used = CASE WHEN web_search_daily_date = :day THEN GREATEST(web_search_daily_used - 1, 0) ELSE web_search_daily_used END "
            + "WHERE id = :id", nativeQuery = true)
    int releaseWebSearch(@Param("id") String id, @Param("day") LocalDate day);

    @Modifying
    @Query(value = "UPDATE client_credentials SET web_search_used = 0, web_search_reset_at = :at WHERE id = :id", nativeQuery = true)
    int resetWebSearch(@Param("id") String id, @Param("at") LocalDateTime at);

    @Modifying
    @Query(value = "UPDATE client_credentials SET web_search_daily_used = 0 WHERE id = :id", nativeQuery = true)
    int resetDailyWebSearch(@Param("id") String id);

    @Modifying
    @Query(value = "UPDATE client_credentials SET chat_calls_used = 0, chat_calls_reset_at = :at WHERE id = :id", nativeQuery = true)
    int resetChatCalls(@Param("id") String id, @Param("at") LocalDateTime at);

    List<ClientCredential> findByOwnerIdOrderByUpdatedAtDesc(String ownerId);
    List<ClientCredential> findAllByOrderByUpdatedAtDesc();
    Optional<ClientCredential> findByOwnerIdAndClientTypeAndClientIdHash(String ownerId, String clientType, String clientIdHash);
    long countByStatus(String status);
    long countByOwnerIdAndStatus(String ownerId, String status);
}
