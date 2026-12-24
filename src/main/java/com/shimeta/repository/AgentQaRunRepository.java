package com.shimeta.repository;

import com.shimeta.model.AgentQaRun;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface AgentQaRunRepository extends JpaRepository<AgentQaRun, String> {

    List<AgentQaRun> findTop30ByAgentIdOrderByCreatedAtDesc(String agentId);

    List<AgentQaRun> findByAgentIdAndStatusIn(String agentId, Collection<String> statuses);

    List<AgentQaRun> findByStatusIn(Collection<String> statuses);
}
