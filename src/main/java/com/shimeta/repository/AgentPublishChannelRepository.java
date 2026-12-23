package com.shimeta.repository;

import com.shimeta.model.AgentPublishChannel;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface AgentPublishChannelRepository extends JpaRepository<AgentPublishChannel, String> {

    List<AgentPublishChannel> findByAgentIdOrderByCreatedAtDesc(String agentId);

    List<AgentPublishChannel> findByAgentIdAndChannelTypeOrderByCreatedAtDesc(String agentId, String channelType);

    Optional<AgentPublishChannel> findByIdAndAgentId(String id, String agentId);

    Optional<AgentPublishChannel> findByCode(String code);

    long countByAgentId(String agentId);

    @Transactional
    @Modifying
    @Query(value = "UPDATE agent_publish_channels SET "
            + "message_count = message_count + 1, "
            + "token_count = token_count + :tokens, "
            + "daily_token_used = CASE WHEN daily_token_date = :today THEN daily_token_used + :tokens ELSE :tokens END, "
            + "daily_token_date = :today, "
            + "last_used_at = :now, "
            + "last_error = NULL, "
            + "last_error_at = NULL "
            + "WHERE id = :id", nativeQuery = true)
    int recordSuccessUsage(@Param("id") String id,
                           @Param("tokens") long tokens,
                           @Param("today") LocalDate today,
                           @Param("now") LocalDateTime now);

    @Transactional
    @Modifying
    @Query(value = "UPDATE agent_publish_channels SET last_error = :err, last_error_at = :now WHERE id = :id",
            nativeQuery = true)
    int recordError(@Param("id") String id,
                    @Param("err") String err,
                    @Param("now") LocalDateTime now);
}
