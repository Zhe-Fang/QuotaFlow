package com.quotaflow.billing.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "wallet_topups")
public class WalletTopupEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "topup_ref", nullable = false, unique = true, length = 64)
    private String topupRef;

    @Column(name = "amount_micro_usd", nullable = false)
    private long amountMicroUsd;

    @Column(nullable = false, length = 128)
    private String remark = "";

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getTopupRef() { return topupRef; }
    public void setTopupRef(String topupRef) { this.topupRef = topupRef; }
    public long getAmountMicroUsd() { return amountMicroUsd; }
    public void setAmountMicroUsd(long amountMicroUsd) { this.amountMicroUsd = amountMicroUsd; }
    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
