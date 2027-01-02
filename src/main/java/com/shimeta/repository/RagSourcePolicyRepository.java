package com.shimeta.repository;

import com.shimeta.model.RagSourcePolicy;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface RagSourcePolicyRepository extends JpaRepository<RagSourcePolicy, String> {

    List<RagSourcePolicy> findByKbId(String kbId);
}
