package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;

public interface WorkflowEnvRepository extends JpaRepository<WorkflowEnvRecord, String> {
}
