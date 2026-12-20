package com.quotaflow.billing.controller;

import com.quotaflow.billing.entity.WalletTopupEntity;
import com.quotaflow.billing.service.BillingOutboxRelayService;
import com.quotaflow.billing.service.WalletReconciliationService;
import com.quotaflow.billing.service.WalletService;
import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.constant.QuotaFlowConstants;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/billing")
public class BillingAdminController {

    private final WalletService walletService;
    private final BillingOutboxRelayService outboxRelayService;
    private final WalletReconciliationService reconciliationService;

    public BillingAdminController(
            WalletService walletService,
            BillingOutboxRelayService outboxRelayService,
            WalletReconciliationService reconciliationService
    ) {
        this.walletService = walletService;
        this.outboxRelayService = outboxRelayService;
        this.reconciliationService = reconciliationService;
    }

    @GetMapping("/outbox/stats")
    public ApiResponse<BillingOutboxRelayService.OutboxStats> outboxStats(
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(outboxRelayService.getStats(), requestId);
    }

    @GetMapping("/wallets")
    public ApiResponse<List<WalletService.WalletSnapshot>> listWallets(
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(walletService.listAllWallets(), requestId);
    }

    @GetMapping("/wallets/{tenantId}")
    public ApiResponse<WalletService.WalletSnapshot> getWallet(
            @PathVariable Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(walletService.getWalletSnapshot(tenantId), requestId);
    }

    @PostMapping("/wallets/{tenantId}/topup")
    public ApiResponse<WalletService.WalletSnapshot> topUp(
            @PathVariable Long tenantId,
            @Valid @RequestBody TopUpRequest request,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(
                walletService.topUp(tenantId, request.amountMicroUsd(), request.topupRef(), request.remark()),
                requestId
        );
    }

    @PostMapping("/wallets/{tenantId}/sync")
    public ApiResponse<WalletService.WalletSnapshot> syncBalance(
            @PathVariable Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(walletService.syncBalanceToMysql(tenantId), requestId);
    }

    @PostMapping("/wallets/sync-all")
    public ApiResponse<Map<String, Integer>> syncAllWallets(
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(Map.of("syncedCount", walletService.syncAllDriftedWallets()), requestId);
    }

    @GetMapping("/wallets/{tenantId}/reconcile")
    public ApiResponse<WalletService.ReconciliationReport> auditReconciliation(
            @PathVariable Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(reconciliationService.reconcileTenant(tenantId, false), requestId);
    }

    @PostMapping("/wallets/{tenantId}/reconcile")
    public ApiResponse<WalletService.ReconciliationReport> executeReconciliation(
            @PathVariable Long tenantId,
            @RequestParam(defaultValue = "false") boolean autoRepair,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(reconciliationService.reconcileTenant(tenantId, autoRepair), requestId);
    }

    @GetMapping("/wallets/{tenantId}/topups")
    public ApiResponse<List<WalletTopupEntity>> recentTopups(
            @PathVariable Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(walletService.listRecentTopups(tenantId), requestId);
    }

    public record TopUpRequest(
            @Min(1) @Max(1_000_000_000_000L) long amountMicroUsd,
            @Size(max = 64) String topupRef,
            @Size(max = 128) String remark
    ) {}
}
