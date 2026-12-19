package com.quotaflow.billing.repository;

import com.quotaflow.billing.entity.WalletTopupEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface WalletTopupRepository extends JpaRepository<WalletTopupEntity, Long> {
    Optional<WalletTopupEntity> findByTopupRef(String topupRef);
    List<WalletTopupEntity> findTop20ByTenantIdOrderByIdDesc(Long tenantId);
}
