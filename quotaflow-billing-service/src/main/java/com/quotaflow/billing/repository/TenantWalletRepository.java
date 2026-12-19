package com.quotaflow.billing.repository;

import com.quotaflow.billing.entity.TenantWalletEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TenantWalletRepository extends JpaRepository<TenantWalletEntity, Long> {
}
