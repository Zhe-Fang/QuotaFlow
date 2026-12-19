package com.quotaflow.ledger.repository;

import com.quotaflow.ledger.entity.UsageLedgerEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface UsageLedgerRepository extends JpaRepository<UsageLedgerEntity, Long> {

    List<UsageLedgerEntity> findTop50ByOrderByOccurredAtDesc();

    List<UsageLedgerEntity> findTop50ByTenantIdOrderByOccurredAtDesc(Long tenantId);

    /**
     * Keyset (cursor) pagination backed by idx_usage_ledger_tenant_id / idx_usage_ledger_tenant_model_id.
     * Avoids deep OFFSET scans by seeking directly to id < :cursorId in descending PK order.
     */
    @Query("""
            SELECT u FROM UsageLedgerEntity u
            WHERE (:tenantId IS NULL OR u.tenantId = :tenantId)
              AND (:modelName IS NULL OR u.modelName = :modelName)
              AND (:cursorId IS NULL OR u.id < :cursorId)
            ORDER BY u.id DESC
            """)
    List<UsageLedgerEntity> findCursorPage(
            @Param("tenantId") Long tenantId,
            @Param("modelName") String modelName,
            @Param("cursorId") Long cursorId,
            Pageable pageable
    );

    @Query("""
            SELECT COUNT(u), COALESCE(SUM(u.totalTokens), 0), COALESCE(SUM(u.actualCostMicroUsd), 0), COALESCE(AVG(u.latencyMs), 0)
            FROM UsageLedgerEntity u
            WHERE (:tenantId IS NULL OR u.tenantId = :tenantId)
            """)
    List<Object[]> aggregateSummary(@Param("tenantId") Long tenantId);

    @Query("""
            SELECT u.modelName, COUNT(u), COALESCE(SUM(u.totalTokens), 0), COALESCE(SUM(u.actualCostMicroUsd), 0), COALESCE(AVG(u.latencyMs), 0)
            FROM UsageLedgerEntity u
            WHERE (:tenantId IS NULL OR u.tenantId = :tenantId)
            GROUP BY u.modelName
            ORDER BY COALESCE(SUM(u.actualCostMicroUsd), 0) DESC
            """)
    List<Object[]> breakdownByModel(@Param("tenantId") Long tenantId);

    @Query("""
            SELECT u.channelName, COUNT(u), COALESCE(SUM(u.totalTokens), 0), COALESCE(SUM(u.actualCostMicroUsd), 0), COALESCE(AVG(u.latencyMs), 0)
            FROM UsageLedgerEntity u
            WHERE (:tenantId IS NULL OR u.tenantId = :tenantId)
            GROUP BY u.channelName
            ORDER BY COUNT(u) DESC
            """)
    List<Object[]> breakdownByChannel(@Param("tenantId") Long tenantId);
}
