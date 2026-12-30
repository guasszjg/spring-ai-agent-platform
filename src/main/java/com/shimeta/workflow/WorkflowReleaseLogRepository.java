package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface WorkflowReleaseLogRepository extends JpaRepository<WorkflowReleaseLog, String> {

    List<WorkflowReleaseLog> findTop30ByWorkflowIdOrderByCreatedAtDesc(String workflowId);
}
