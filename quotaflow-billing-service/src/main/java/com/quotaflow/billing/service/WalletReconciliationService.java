package com.quotaflow.billing.service;

import com.quotaflow.billing.client.LedgerServiceClient;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.dto.TenantLedgerTotals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
    private final BillingOutboxRelayService outboxRelayService;
    private final RedisQuotaEngine quotaEngine;

    public WalletReconciliationService(
            WalletService walletService,
            LedgerServiceClient ledgerServiceClient
    ) {
        this(walletService, ledgerServiceClient, null, null);
    }

    public WalletReconciliationService(
            WalletService walletService,
            LedgerServiceClient ledgerServiceClient,
            BillingOutboxRelayService outboxRelayService
    ) {
        this(walletService, ledgerServiceClient, outboxRelayService, null);
    }

    @Autowired
    public WalletReconciliationService(
            WalletService walletService,
            LedgerServiceClient ledgerServiceClient,
            BillingOutboxRelayService outboxRelayService,
            RedisQuotaEngine quotaEngine
    ) {
        this.walletService = walletService;
        this.ledgerServiceClient = ledgerServiceClient;
        this.outboxRelayService = outboxRelayService;
        this.quotaEngine = quotaEngine;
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
        if (autoRepair) {
            if (outboxRelayService != null) {
                BillingOutboxRelayService.OutboxStats outbox = outboxRelayService.getStats();
                long inFlightOutbox = outbox.pending() + outbox.processing();
                if (inFlightOutbox > 0) {
                    throw new QuotaFlowException(
                            ErrorCode.BAD_REQUEST,
                            "Cannot auto-repair wallet while " + inFlightOutbox
                                    + " billing outbox event(s) are still in-flight (pending=" + outbox.pending()
                                    + ", processing=" + outbox.processing() + "); retry once outbox drains"
                    );
                }
            }
            if (quotaEngine != null) {
                long activeReserves = quotaEngine.countActiveReservations(tenantId);
                if (activeReserves > 0) {
                    throw new QuotaFlowException(
                            ErrorCode.BAD_REQUEST,
                            "Cannot auto-repair wallet for tenant " + tenantId + " while " + activeReserves
                                    + " in-flight reservation(s) are still active; retry once streaming/pending requests complete"
                    );
                }
            }
        }
        TenantLedgerTotals totals = ledgerServiceClient.getTenantTotals(tenantId);
        return walletService.reconcileBalance(
                tenantId,
                totals.totalRequests(),
                totals.totalCostMicroUsd(),
                autoRepair
        );
    }
}
