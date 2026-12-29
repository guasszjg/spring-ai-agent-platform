package com.shimeta.workflow;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface WorkflowRecordRepository extends JpaRepository<WorkflowRecord, String> {

    List<WorkflowRecord> findByOwnerId(String ownerId);

    /** 保存草稿、发布都先锁住这一行，避免并发覆盖 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from WorkflowRecord w where w.id = :id")
    Optional<WorkflowRecord> lock(@Param("id") String id);
}