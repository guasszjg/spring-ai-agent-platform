package com.shimeta.repository;

import com.shimeta.model.AgentQaResult;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface AgentQaResultRepository extends JpaRepository<AgentQaResult, String> {

    List<AgentQaResult> findByRunIdOrderBySeqAsc(String runId);

    @Transactional
    void deleteByRunId(String runId);
}
