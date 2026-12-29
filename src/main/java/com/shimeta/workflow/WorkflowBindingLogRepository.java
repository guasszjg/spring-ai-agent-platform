package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface WorkflowBindingLogRepository extends JpaRepository<WorkflowBindingLog, String> {

    List<WorkflowBindingLog> findTop20ByAgentIdOrderByCreatedAtDesc(String agentId);
}