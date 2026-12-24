package com.shimeta.repository;

import com.shimeta.model.ModelUsageDefault;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface ModelUsageDefaultRepository extends JpaRepository<ModelUsageDefault, String> {
}
