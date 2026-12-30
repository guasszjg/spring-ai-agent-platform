package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;

public interface WorkflowAlertRepository extends JpaRepository<WorkflowAlert, String> {
}
