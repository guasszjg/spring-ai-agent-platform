package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface WorkflowTemplateRepository extends JpaRepository<WorkflowTemplate, String> {

    List<WorkflowTemplate> findByOwnerIdOrderByCreatedAtDesc(String ownerId);
}
