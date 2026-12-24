package com.quotaflow.ledger.service;

import com.quotaflow.ledger.controller.LedgerQueryController;
import com.quotaflow.ledger.entity.AlertRecordEntity;
import com.quotaflow.ledger.entity.UsageLedgerEntity;
import com.quotaflow.ledger.repository.AlertRecordRepository;
import com.quotaflow.ledger.repository.UsageLedgerRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Encapsulates keyset ledger pagination, usage aggregations, breakdowns, and alert queries.
 */
@Service
@Transactional(readOnly = true)
public class LedgerQueryService {

    private final UsageLedgerRepository ledgerRepository;
    private final AlertRecordRepository alertRepository;

    public LedgerQueryService(UsageLedgerRepository ledgerRepository, AlertRecordRepository alertRepository) {
        this.ledgerRepository = ledgerRepository;
        this.alertRepository = alertRepository;
    }

    public List<UsageLedgerEntity> recentUsage(Long tenantId, String modelName, Long cursorId, int limit) {
        int safeLimit = clampLimit(limit);
        String normalizedModel = normalizeModel(modelName);
        return ledgerRepository.findCursorPage(tenantId, normalizedModel, cursorId, PageRequest.of(0, safeLimit));
    }

    public LedgerQueryController.CursorPage pagedUsage(Long tenantId, String modelName, Long cursorId, int limit) {
        int safeLimit = clampLimit(limit);
        String normalizedModel = normalizeModel(modelName);
        List<UsageLedgerEntity> fetched = ledgerRepository.findCursorPage(
                tenantId, normalizedModel, cursorId, PageRequest.of(0, safeLimit + 1));
        boolean hasMore = fetched.size() > safeLimit;
        List<UsageLedgerEntity> items = hasMore ? fetched.subList(0, safeLimit) : fetched;
        Long nextCursorId = (hasMore && !items.isEmpty()) ? items.get(items.size() - 1).getId() : null;
        return new LedgerQueryController.CursorPage(items, nextCursorId, hasMore, safeLimit);
    }

    public LedgerQueryController.UsageSummary summary(Long tenantId) {
        List<Object[]> rows = ledgerRepository.aggregateSummary(tenantId);
        Object[] row = rows.isEmpty() ? new Object[]{0L, 0L, 0L, 0.0} : rows.get(0);
        return new LedgerQueryController.UsageSummary(
                ((Number) row[0]).longValue(),
                ((Number) row[1]).longValue(),
                ((Number) row[2]).longValue(),
                ((Number) row[3]).doubleValue()
        );
    }

    public LedgerQueryController.UsageBreakdown breakdown(Long tenantId) {
        List<LedgerQueryController.BreakdownItem> byModel = toBreakdownItems(ledgerRepository.breakdownByModel(tenantId));
        List<LedgerQueryController.BreakdownItem> byChannel = toBreakdownItems(ledgerRepository.breakdownByChannel(tenantId));
        return new LedgerQueryController.UsageBreakdown(byModel, byChannel);
    }

    public List<AlertRecordEntity> recentAlerts(Long tenantId) {
        return tenantId == null
                ? alertRepository.findTop30ByOrderByCreatedAtDesc()
                : alertRepository.findTop30ByTenantIdOrderByCreatedAtDesc(tenantId);
    }

    private List<LedgerQueryController.BreakdownItem> toBreakdownItems(List<Object[]> rows) {
        return rows.stream()
                .map(r -> new LedgerQueryController.BreakdownItem(
                        String.valueOf(r[0]),
                        ((Number) r[1]).longValue(),
                        ((Number) r[2]).longValue(),
                        ((Number) r[3]).longValue(),
                        ((Number) r[4]).doubleValue()
                ))
                .toList();
    }

    private int clampLimit(int limit) {
        return Math.max(1, Math.min(limit, 100));
    }

    private String normalizeModel(String modelName) {
        return (modelName == null || modelName.isBlank()) ? null : modelName.trim();
    }
}
