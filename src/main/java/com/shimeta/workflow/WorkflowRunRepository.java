package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface WorkflowRunRepository extends JpaRepository<WorkflowRun, String>, JpaSpecificationExecutor<WorkflowRun> {

    @Transactional
    @Modifying
    @Query("delete from WorkflowRun r where r.startedAt < :before")
    int deleteBefore(@Param("before") LocalDateTime before);

    Optional<WorkflowRun> findFirstByWorkflowIdAndMessageId(String workflowId, String messageId);

    List<WorkflowRun> findTop200ByWorkflowIdAndChannelNotAndStartedAtAfterOrderByStartedAtDesc(
            String workflowId, String channel, LocalDateTime after);
}
