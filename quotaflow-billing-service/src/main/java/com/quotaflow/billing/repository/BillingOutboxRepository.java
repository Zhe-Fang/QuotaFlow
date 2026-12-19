package com.quotaflow.billing.repository;

import com.quotaflow.billing.entity.BillingOutboxEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface BillingOutboxRepository extends JpaRepository<BillingOutboxEntity, Long> {
    List<BillingOutboxEntity> findTop50ByStatusAndNextRetryAtLessThanEqualOrderByIdAsc(String status, Instant now);
    long countByStatus(String status);
}
