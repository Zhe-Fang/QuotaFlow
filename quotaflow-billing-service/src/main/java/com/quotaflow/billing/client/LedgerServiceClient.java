package com.quotaflow.billing.client;

import com.quotaflow.common.dto.TenantLedgerTotals;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

/**
 * OpenFeign RPC client calling quotaflow-ledger-service via Nacos discovery
 * for cross-service wallet-vs-ledger bookkeeping reconciliation.
 */
@FeignClient(name = "quotaflow-ledger-service")
public interface LedgerServiceClient {

    @GetMapping("/internal/ledger/tenants/{tenantId}/totals")
    TenantLedgerTotals getTenantTotals(@PathVariable("tenantId") Long tenantId);
}
