package com.quotaflow.billing.repository;

import com.quotaflow.billing.entity.BillingOutboxEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

public interface BillingOutboxRepository extends JpaRepository<BillingOutboxEntity, Long> {
    List<BillingOutboxEntity> findTop50ByStatusAndNextRetryAtLessThanEqualOrderByIdAsc(String status, Instant now);

    /**
     * Multi-instance safe batch claim using MySQL 8+ FOR UPDATE SKIP LOCKED.
     * Queries a single status ordered by (next_retry_at ASC, id ASC) matching idx_outbox_status_retry(status, next_retry_at, id)
     * so InnoDB performs an index-ordered scan with ZERO filesort and locks strictly LIMIT rows instead of scanning/locking all due rows.
     */
    @Query(value = """
            SELECT * FROM billing_outbox FORCE INDEX (idx_outbox_status_retry)
            WHERE status = :status AND next_retry_at <= :now
            ORDER BY next_retry_at ASC, id ASC
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<BillingOutboxEntity> lockDueByStatusForUpdateSkipLocked(
            @Param("status") String status,
            @Param("now") Instant now,
            @Param("limit") int limit
    );

    long countByStatus(String status);

    @Query("SELECT o.status, COUNT(o) FROM BillingOutboxEntity o GROUP BY o.status")
    List<Object[]> countGroupedByStatus();

    @Modifying
    @Transactional
    @Query(value = """
            UPDATE billing_outbox
            SET status = 'SENT', last_error = '', updated_at = :now
            WHERE id = :id AND status = 'PROCESSING'
            """, nativeQuery = true)
    int markSentIfProcessing(@Param("id") Long id, @Param("now") Instant now);

    @Modifying
    @Transactional
    @Query(value = """
            UPDATE billing_outbox
            SET status = :newStatus, retry_count = :retryCount, next_retry_at = :nextRetryAt,
                last_error = :lastError, updated_at = :now
            WHERE id = :id AND status = 'PROCESSING'
            """, nativeQuery = true)
    int markFailureIfProcessing(
            @Param("id") Long id,
            @Param("newStatus") String newStatus,
            @Param("retryCount") int retryCount,
            @Param("nextRetryAt") Instant nextRetryAt,
            @Param("lastError") String lastError,
            @Param("now") Instant now
    );
}
