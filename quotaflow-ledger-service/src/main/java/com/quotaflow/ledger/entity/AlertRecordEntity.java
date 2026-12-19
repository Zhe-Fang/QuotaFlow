package com.quotaflow.ledger.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "alert_records")
public class AlertRecordEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "alert_type", nullable = false, length = 32)
    private String alertType;

    @Column(nullable = false, length = 255)
    private String message;

    @Column(name = "balance_micro_usd", nullable = false)
    private long balanceMicroUsd;

    @Column(name = "threshold_micro_usd", nullable = false)
    private long thresholdMicroUsd;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public String getAlertType() { return alertType; }
    public void setAlertType(String alertType) { this.alertType = alertType; }
    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }
    public long getBalanceMicroUsd() { return balanceMicroUsd; }
    public void setBalanceMicroUsd(long balanceMicroUsd) { this.balanceMicroUsd = balanceMicroUsd; }
    public long getThresholdMicroUsd() { return thresholdMicroUsd; }
    public void setThresholdMicroUsd(long thresholdMicroUsd) { this.thresholdMicroUsd = thresholdMicroUsd; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
