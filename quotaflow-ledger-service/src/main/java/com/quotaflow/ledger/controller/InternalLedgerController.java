package com.quotaflow.ledger.controller;

import com.quotaflow.common.dto.TenantLedgerTotals;
import com.quotaflow.ledger.repository.UsageLedgerRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Internal RPC endpoint called by quotaflow-billing-service via OpenFeign
 * for deterministic wallet-vs-ledger reconciliation.
 */
@RestController
@RequestMapping("/internal/ledger")
public class InternalLedgerController {

    private final UsageLedgerRepository ledgerRepository;

    public InternalLedgerController(UsageLedgerRepository ledgerRepository) {
        this.ledgerRepository = ledgerRepository;
    }

    @GetMapping("/tenants/{tenantId}/totals")
    public TenantLedgerTotals tenantTotals(@PathVariable Long tenantId) {
        List<Object[]> rows = ledgerRepository.aggregateSummary(tenantId);
        Object[] row = rows.isEmpty() ? new Object[]{0L, 0L, 0L, 0.0} : rows.get(0);
        long totalRequests = ((Number) row[0]).longValue();
        long totalCostMicroUsd = ((Number) row[2]).longValue();
        return new TenantLedgerTotals(tenantId, totalRequests, totalCostMicroUsd);
    }
}
