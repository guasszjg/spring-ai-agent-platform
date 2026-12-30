package com.shimeta.workflow;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface WorkflowVersionRepository extends JpaRepository<WorkflowVersion, String> {

    List<WorkflowVersion> findByWorkflowIdOrderByVersionNoDesc(String workflowId);

    /** 含已删除的：只用来给新版本编号 */
    Optional<WorkflowVersion> findFirstByWorkflowIdOrderByVersionNoDesc(String workflowId);

    Optional<WorkflowVersion> findFirstByWorkflowIdAndDeletedFalseOrderByVersionNoDesc(String workflowId);
}