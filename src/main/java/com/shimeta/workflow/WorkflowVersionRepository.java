package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface WorkflowVersionRepository extends JpaRepository<WorkflowVersion, String> {

    List<WorkflowVersion> findByWorkflowIdOrderByVersionNoDesc(String workflowId);

    Optional<WorkflowVersion> findFirstByWorkflowIdOrderByVersionNoDesc(String workflowId);
}