package com.quotaflow.common.dto;

/**
 * Aggregated durable ledger totals for a tenant, used by billing-service reconciliation.
 */
public record TenantLedgerTotals(
        Long tenantId,
        long totalRequests,
        long totalCostMicroUsd
) {}
