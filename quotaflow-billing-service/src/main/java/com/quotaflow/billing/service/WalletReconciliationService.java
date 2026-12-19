package com.quotaflow.billing.service;

import com.quotaflow.billing.client.LedgerServiceClient;
import com.quotaflow.common.dto.TenantLedgerTotals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Automated Redis <-> MySQL wallet checkpointing and deterministic ledger reconciliation.
 */
@Service
public class WalletReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(WalletReconciliationService.class);

    private final WalletService walletService;
    private final LedgerServiceClient ledgerServiceClient;

    public WalletReconciliationService(
            WalletService walletService,
            LedgerServiceClient ledgerServiceClient
    ) {
        this.walletService = walletService;
        this.ledgerServiceClient = ledgerServiceClient;
    }

    /**
     * Periodically flushes drifted Redis quota balances back into MySQL tenant_wallets
     * so MySQL stays an up-to-date checkpoint without adding MySQL write latency to /v1/chat/completions.
     */
    @Scheduled(fixedDelayString = "${quotaflow.wallet.sync-interval-ms:30000}")
    public void scheduledSyncDriftedWallets() {
        try {
            int synced = walletService.syncAllDriftedWallets();
            if (synced > 0) {
                log.info("Scheduled wallet checkpoint synced {} drifted tenant wallet(s) to MySQL", synced);
            }
        } catch (Exception ex) {
            log.warn("Scheduled wallet checkpoint sync skipped due to error: {}", ex.getMessage());
        }
    }

    /**
     * Audits a tenant's Redis + MySQL wallet balance against durable ledger totals
     * (total_topup - ledger_total_cost) and optionally repairs any detected drift.
     */
    public WalletService.ReconciliationReport reconcileTenant(Long tenantId, boolean autoRepair) {
        TenantLedgerTotals totals = ledgerServiceClient.getTenantTotals(tenantId);
        return walletService.reconcileBalance(
                tenantId,
                totals.totalRequests(),
                totals.totalCostMicroUsd(),
                autoRepair
        );
    }
}
