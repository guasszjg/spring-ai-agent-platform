package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface WorkflowAlertEventRepository extends JpaRepository<WorkflowAlertEvent, String> {

    List<WorkflowAlertEvent> findTop20ByWorkflowIdOrderByCreatedAtDesc(String workflowId);

    Optional<WorkflowAlertEvent> findFirstByWorkflowIdAndKindOrderByCreatedAtDesc(String workflowId, String kind);
}
