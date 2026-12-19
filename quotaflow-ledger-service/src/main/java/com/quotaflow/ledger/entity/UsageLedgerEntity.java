package com.quotaflow.ledger.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "usage_ledger")
public class UsageLedgerEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "request_id", nullable = false, unique = true, length = 64)
    private String requestId;

    @Column(name = "tenant_id", nullable = false)
    private Long tenantId;

    @Column(name = "api_key_id", nullable = false)
    private Long apiKeyId;

    @Column(name = "model_name", nullable = false, length = 64)
    private String modelName;

    @Column(name = "channel_name", nullable = false, length = 64)
    private String channelName;

    @Column(name = "prompt_tokens", nullable = false)
    private int promptTokens;

    @Column(name = "completion_tokens", nullable = false)
    private int completionTokens;

    @Column(name = "total_tokens", nullable = false)
    private int totalTokens;

    @Column(name = "reserved_micro_usd", nullable = false)
    private long reservedMicroUsd;

    @Column(name = "actual_cost_micro_usd", nullable = false)
    private long actualCostMicroUsd;

    @Column(name = "balance_after_micro_usd", nullable = false)
    private long balanceAfterMicroUsd;

    @Column(name = "latency_ms", nullable = false)
    private long latencyMs;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }
    public Long getTenantId() { return tenantId; }
    public void setTenantId(Long tenantId) { this.tenantId = tenantId; }
    public Long getApiKeyId() { return apiKeyId; }
    public void setApiKeyId(Long apiKeyId) { this.apiKeyId = apiKeyId; }
    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }
    public String getChannelName() { return channelName; }
    public void setChannelName(String channelName) { this.channelName = channelName; }
    public int getPromptTokens() { return promptTokens; }
    public void setPromptTokens(int promptTokens) { this.promptTokens = promptTokens; }
    public int getCompletionTokens() { return completionTokens; }
    public void setCompletionTokens(int completionTokens) { this.completionTokens = completionTokens; }
    public int getTotalTokens() { return totalTokens; }
    public void setTotalTokens(int totalTokens) { this.totalTokens = totalTokens; }
    public long getReservedMicroUsd() { return reservedMicroUsd; }
    public void setReservedMicroUsd(long reservedMicroUsd) { this.reservedMicroUsd = reservedMicroUsd; }
    public long getActualCostMicroUsd() { return actualCostMicroUsd; }
    public void setActualCostMicroUsd(long actualCostMicroUsd) { this.actualCostMicroUsd = actualCostMicroUsd; }
    public long getBalanceAfterMicroUsd() { return balanceAfterMicroUsd; }
    public void setBalanceAfterMicroUsd(long balanceAfterMicroUsd) { this.balanceAfterMicroUsd = balanceAfterMicroUsd; }
    public long getLatencyMs() { return latencyMs; }
    public void setLatencyMs(long latencyMs) { this.latencyMs = latencyMs; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Instant getOccurredAt() { return occurredAt; }
    public void setOccurredAt(Instant occurredAt) { this.occurredAt = occurredAt; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
