package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

public interface WorkflowSessionRepository extends JpaRepository<WorkflowSession, String> {

    @Modifying
    @Transactional
    @Query("delete from WorkflowSession s where s.expiresAt < :now")
    void deleteExpired(@Param("now") LocalDateTime now);
}
