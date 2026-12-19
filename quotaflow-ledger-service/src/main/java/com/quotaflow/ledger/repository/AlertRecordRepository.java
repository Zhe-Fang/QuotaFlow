package com.quotaflow.ledger.repository;

import com.quotaflow.ledger.entity.AlertRecordEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AlertRecordRepository extends JpaRepository<AlertRecordEntity, Long> {
    List<AlertRecordEntity> findTop30ByOrderByCreatedAtDesc();
    List<AlertRecordEntity> findTop30ByTenantIdOrderByCreatedAtDesc(Long tenantId);
}
