package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface WorkflowTriggerRepository extends JpaRepository<WorkflowTrigger, String> {

    List<WorkflowTrigger> findByWorkflowIdOrderByCreatedAtAsc(String workflowId);

    Optional<WorkflowTrigger> findByTokenHash(String tokenHash);

    List<WorkflowTrigger> findByTypeAndEnabledTrueAndNextAtLessThanEqual(String type, LocalDateTime now);
}
