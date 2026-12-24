package com.shimeta.repository;

import com.shimeta.model.AgentQaCase;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AgentQaCaseRepository extends JpaRepository<AgentQaCase, String> {

    List<AgentQaCase> findByAgentIdOrderByCreatedAtAsc(String agentId);

    long countByAgentId(String agentId);
}
