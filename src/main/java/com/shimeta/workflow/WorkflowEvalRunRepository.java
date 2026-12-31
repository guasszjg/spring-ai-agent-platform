package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface WorkflowEvalRunRepository extends JpaRepository<WorkflowEvalRun, String> {

    List<WorkflowEvalRun> findTop20ByWorkflowIdOrderByCreatedAtDesc(String workflowId);

    Optional<WorkflowEvalRun> findFirstByWorkflowIdAndVersionNoAndStatusOrderByCreatedAtDesc(
            String workflowId, Integer versionNo, String status);

    List<WorkflowEvalRun> findByStatus(String status);
}
