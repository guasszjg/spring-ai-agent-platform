package com.shimeta.workflow;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

public interface WorkflowTaskRepository extends JpaRepository<WorkflowTask, String> {

    Page<WorkflowTask> findByWorkflowIdOrderByCreatedAtDesc(String workflowId, Pageable page);

    List<WorkflowTask> findByWorkflowIdAndBatchIdOrderByIdAsc(String workflowId, String batchId);

    List<WorkflowTask> findByStatusIn(Collection<String> statuses);

    @Transactional
    @Modifying
    @Query("delete from WorkflowTask t where t.createdAt < :before")
    int deleteBefore(@Param("before") LocalDateTime before);
}
