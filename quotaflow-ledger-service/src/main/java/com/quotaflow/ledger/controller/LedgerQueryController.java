package com.quotaflow.ledger.controller;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.ledger.entity.AlertRecordEntity;
import com.quotaflow.ledger.entity.UsageLedgerEntity;
import com.quotaflow.ledger.repository.AlertRecordRepository;
import com.quotaflow.ledger.repository.UsageLedgerRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/ledger")
public class LedgerQueryController {

    private final UsageLedgerRepository ledgerRepository;
    private final AlertRecordRepository alertRepository;

    public LedgerQueryController(
            UsageLedgerRepository ledgerRepository,
            AlertRecordRepository alertRepository
    ) {
        this.ledgerRepository = ledgerRepository;
        this.alertRepository = alertRepository;
    }

    @GetMapping("/usage")
    public ApiResponse<List<UsageLedgerEntity>> recentUsage(
            @RequestParam(required = false) Long tenantId,
            @RequestParam(required = false) String modelName,
            @RequestParam(required = false) Long cursorId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        String normalizedModel = (modelName == null || modelName.isBlank()) ? null : modelName.trim();
        List<UsageLedgerEntity> rows = ledgerRepository.findCursorPage(
                tenantId, normalizedModel, cursorId, PageRequest.of(0, safeLimit));
        return ApiResponse.ok(rows, requestId);
    }

    /**
     * Keyset (cursor) paginated ledger endpoint: fetches limit+1 rows to determine hasMore
     * without running an expensive COUNT(*) or deep OFFSET scan.
     */
    @GetMapping("/usage/page")
    public ApiResponse<CursorPage> pagedUsage(
            @RequestParam(required = false) Long tenantId,
            @RequestParam(required = false) String modelName,
            @RequestParam(required = false) Long cursorId,
            @RequestParam(defaultValue = "20") int limit,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        int safeLimit = Math.max(1, Math.min(limit, 100));
        String normalizedModel = (modelName == null || modelName.isBlank()) ? null : modelName.trim();
        List<UsageLedgerEntity> fetched = ledgerRepository.findCursorPage(
                tenantId, normalizedModel, cursorId, PageRequest.of(0, safeLimit + 1));
        boolean hasMore = fetched.size() > safeLimit;
        List<UsageLedgerEntity> items = hasMore ? fetched.subList(0, safeLimit) : fetched;
        Long nextCursorId = (hasMore && !items.isEmpty()) ? items.get(items.size() - 1).getId() : null;
        return ApiResponse.ok(new CursorPage(items, nextCursorId, hasMore, safeLimit), requestId);
    }

    @GetMapping("/summary")
    public ApiResponse<UsageSummary> summary(
            @RequestParam(required = false) Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        List<Object[]> rows = ledgerRepository.aggregateSummary(tenantId);
        Object[] row = rows.isEmpty() ? new Object[]{0L, 0L, 0L, 0.0} : rows.get(0);
        long totalRequests = ((Number) row[0]).longValue();
        long totalTokens = ((Number) row[1]).longValue();
        long totalCostMicroUsd = ((Number) row[2]).longValue();
        double avgLatencyMs = ((Number) row[3]).doubleValue();
        return ApiResponse.ok(new UsageSummary(totalRequests, totalTokens, totalCostMicroUsd, avgLatencyMs), requestId);
    }

    @GetMapping("/alerts")
    public ApiResponse<List<AlertRecordEntity>> recentAlerts(
            @RequestParam(required = false) Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        List<AlertRecordEntity> alerts = (tenantId == null)
                ? alertRepository.findTop30ByOrderByCreatedAtDesc()
                : alertRepository.findTop30ByTenantIdOrderByCreatedAtDesc(tenantId);
        return ApiResponse.ok(alerts, requestId);
    }

    @GetMapping("/breakdown")
    public ApiResponse<UsageBreakdown> breakdown(
            @RequestParam(required = false) Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        List<BreakdownItem> byModel = ledgerRepository.breakdownByModel(tenantId).stream()
                .map(r -> new BreakdownItem(
                        String.valueOf(r[0]),
                        ((Number) r[1]).longValue(),
                        ((Number) r[2]).longValue(),
                        ((Number) r[3]).longValue(),
                        ((Number) r[4]).doubleValue()
                ))
                .toList();
        List<BreakdownItem> byChannel = ledgerRepository.breakdownByChannel(tenantId).stream()
                .map(r -> new BreakdownItem(
                        String.valueOf(r[0]),
                        ((Number) r[1]).longValue(),
                        ((Number) r[2]).longValue(),
                        ((Number) r[3]).longValue(),
                        ((Number) r[4]).doubleValue()
                ))
                .toList();
        return ApiResponse.ok(new UsageBreakdown(byModel, byChannel), requestId);
    }

    public record UsageSummary(
            long totalRequests,
            long totalTokens,
            long totalCostMicroUsd,
            double avgLatencyMs
    ) {}

    public record BreakdownItem(
            String name,
            long requests,
            long totalTokens,
            long totalCostMicroUsd,
            double avgLatencyMs
    ) {}

    public record UsageBreakdown(
            List<BreakdownItem> byModel,
            List<BreakdownItem> byChannel
    ) {}

    public record CursorPage(
            List<UsageLedgerEntity> items,
            Long nextCursorId,
            boolean hasMore,
            int limit
    ) {}
}
