package com.shimeta.workflow;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface WorkflowBindingRepository extends JpaRepository<WorkflowBinding, String> {

    List<WorkflowBinding> findByWorkflowId(String workflowId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select b from WorkflowBinding b where b.agentId = :agentId")
    Optional<WorkflowBinding> lock(@Param("agentId") String agentId);
}