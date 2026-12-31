package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface WorkflowEvalCaseRepository extends JpaRepository<WorkflowEvalCase, String> {

    List<WorkflowEvalCase> findByWorkflowIdOrderByCreatedAtAsc(String workflowId);

    long countByWorkflowId(String workflowId);
}
