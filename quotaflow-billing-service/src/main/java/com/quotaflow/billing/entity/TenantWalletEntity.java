package com.quotaflow.billing.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "tenant_wallets")
public class TenantWalletEntity {

    @Id
    @Column(name = "tenant_id")
    private Long tenantId;

    @Column(name = "balance_micro_usd", nullable = false)
    private long balanceMicroUsd;

    @Column(name = "total_topup_micro_usd", nullable = false)
    private long totalTopupMicroUsd;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public long getBalanceMicroUsd() { return balanceMicroUsd; }
    public void setBalanceMicroUsd(long balanceMicroUsd) { this.balanceMicroUsd = balanceMicroUsd; }
    public long getTotalTopupMicroUsd() { return totalTopupMicroUsd; }
    public void setTotalTopupMicroUsd(long totalTopupMicroUsd) { this.totalTopupMicroUsd = totalTopupMicroUsd; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
