package com.quotaflow.billing.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.billing.entity.BillingOutboxEntity;
import com.quotaflow.billing.repository.BillingOutboxRepository;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.event.UsageSettledEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;

/**
 * Multi-instance safe Transactional Outbox relay for UsageSettledEvent.
 * Uses a 2-phase Claim-then-Publish architecture:
 * 1) Short DB transaction executes MySQL 8+ SELECT ... FOR UPDATE SKIP LOCKED to claim due PENDING rows
 *    (or expired PROCESSING leases from crashed pods) and stamps a processing lease (default 120s) without blocking sibling pods.
 * 2) Releases DB locks before publishing to RabbitMQ over the network, avoiding DB connection-pool starvation.
 */
@Service
public class BillingOutboxRelayService {

    private static final Logger log = LoggerFactory.getLogger(BillingOutboxRelayService.class);
    private static final int MAX_RETRIES = 10;
    // Keep batch * confirmTimeout (20 * 5s = 100s) strictly below default processingLeaseSeconds (120s)
    private static final int CLAIM_BATCH_SIZE = 20;

    private final BillingOutboxRepository outboxRepository;
    private final BillingEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final long processingLeaseSeconds;
    private volatile CachedStats cachedStats;

    private record CachedStats(OutboxStats stats, long expiresAtMillis) {}

    public BillingOutboxRelayService(
            BillingOutboxRepository outboxRepository,
            BillingEventPublisher eventPublisher,
            ObjectMapper objectMapper
    ) {
        this(outboxRepository, eventPublisher, objectMapper, null, 120L);
    }

    @Autowired
    public BillingOutboxRelayService(
            BillingOutboxRepository outboxRepository,
            BillingEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate,
            @Value("${quotaflow.outbox.processing-lease-seconds:120}") long processingLeaseSeconds
    ) {
        this.outboxRepository = outboxRepository;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
        this.processingLeaseSeconds = Math.max(5L, processingLeaseSeconds);
    }

    public void enqueueAndPublish(UsageSettledEvent event) {
        Instant now = Instant.now();
        BillingOutboxEntity row = new BillingOutboxEntity();
        row.setRequestId(event.requestId());
        row.setExchangeName(QuotaFlowConstants.MQ_EVENTS_EXCHANGE);
        row.setRoutingKey(QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY);
        // Save with PROCESSING + lease so background relay won't race the request thread;
        // if this pod crashes mid-publish, another pod reclaims the row once the lease expires.
        row.setStatus("PROCESSING");
        row.setNextRetryAt(now.plusSeconds(processingLeaseSeconds));
        try {
            row.setPayloadJson(objectMapper.writeValueAsString(event));
            row = outboxRepository.save(row);
        } catch (Exception ex) {
            log.error("Failed to persist billing_outbox row for requestId={}, falling back to direct publish: {}",
                    event.requestId(), ex.getMessage());
            // Best-effort direct publish; NEVER throw back to the already-settled HTTP request
            eventPublisher.publishUsageSettled(event);
            return;
        }

        tryPublishRow(row, event);
    }

    @Scheduled(fixedDelayString = "${quotaflow.outbox.relay-interval-ms:5000}")
    public void relayPendingEvents() {
        List<BillingOutboxEntity> claimed = claimDueBatch(CLAIM_BATCH_SIZE);
        for (BillingOutboxEntity row : claimed) {
            try {
                UsageSettledEvent event = objectMapper.readValue(row.getPayloadJson(), UsageSettledEvent.class);
                tryPublishRow(row, event);
            } catch (Exception ex) {
                markFailure(row, "Deserialization failed: " + ex.getMessage());
            }
        }
    }

    /**
     * Atomically claims a disjoint batch of due outbox rows across concurrent pods via FOR UPDATE SKIP LOCKED.
     * Commits the lease immediately so no DB locks are held during RabbitMQ network I/O.
     */
    public List<BillingOutboxEntity> claimDueBatch(int limit) {
        Instant now = Instant.now();
        if (transactionTemplate == null) {
            return outboxRepository.findTop50ByStatusAndNextRetryAtLessThanEqualOrderByIdAsc("PENDING", now);
        }
        List<BillingOutboxEntity> claimed = transactionTemplate.execute(status -> {
            List<BillingOutboxEntity> locked = new java.util.ArrayList<>(
                    outboxRepository.lockDueByStatusForUpdateSkipLocked("PENDING", now, limit)
            );
            int remaining = limit - locked.size();
            if (remaining > 0) {
                // Reclaim expired PROCESSING leases left behind if a sibling pod crashed mid-publish
                locked.addAll(outboxRepository.lockDueByStatusForUpdateSkipLocked("PROCESSING", now, remaining));
            }
            if (locked.isEmpty()) {
                return List.of();
            }
            Instant leaseUntil = now.plusSeconds(processingLeaseSeconds);
            for (BillingOutboxEntity row : locked) {
                row.setStatus("PROCESSING");
                row.setNextRetryAt(leaseUntil);
                row.setUpdatedAt(now);
            }
            return outboxRepository.saveAll(locked);
        });
        return claimed != null ? claimed : List.of();
    }

    public OutboxStats getStats() {
        long nowMs = System.currentTimeMillis();
        CachedStats snapshot = cachedStats;
        if (snapshot != null && nowMs < snapshot.expiresAtMillis()) {
            return snapshot.stats();
        }
        OutboxStats fresh = loadStats();
        cachedStats = new CachedStats(fresh, nowMs + 5_000L);
        return fresh;
    }

    private OutboxStats loadStats() {
        List<Object[]> grouped = outboxRepository.countGroupedByStatus();
        if (grouped != null && !grouped.isEmpty()) {
            long pending = 0L;
            long processing = 0L;
            long sent = 0L;
            long failed = 0L;
            for (Object[] row : grouped) {
                if (row == null || row.length < 2 || row[0] == null || row[1] == null) {
                    continue;
                }
                long cnt = ((Number) row[1]).longValue();
                switch (row[0].toString()) {
                    case "PENDING" -> pending = cnt;
                    case "PROCESSING" -> processing = cnt;
                    case "SENT" -> sent = cnt;
                    case "FAILED" -> failed = cnt;
                    default -> {
                    }
                }
            }
            return new OutboxStats(pending, processing, sent, failed);
        }
        return new OutboxStats(
                outboxRepository.countByStatus("PENDING"),
                outboxRepository.countByStatus("PROCESSING"),
                outboxRepository.countByStatus("SENT"),
                outboxRepository.countByStatus("FAILED")
        );
    }

    private void tryPublishRow(BillingOutboxEntity row, UsageSettledEvent event) {
        try {
            eventPublisher.publishUsageSettledOrThrow(event);
            Instant now = Instant.now();
            if (transactionTemplate != null && row.getId() != null) {
                int updated = outboxRepository.markSentIfProcessing(row.getId(), now);
                if (updated == 0) {
                    log.info("Outbox row id={} (requestId={}) was already finalized by another pod",
                            row.getId(), row.getRequestId());
                }
            } else {
                row.setStatus("SENT");
                row.setLastError("");
                row.setUpdatedAt(now);
                outboxRepository.save(row);
            }
        } catch (Exception ex) {
            markFailure(row, ex.getMessage());
        }
    }

    private void markFailure(BillingOutboxEntity row, String errorMsg) {
        int nextRetry = row.getRetryCount() + 1;
        String truncated = errorMsg == null ? "Unknown publish error"
                : errorMsg.substring(0, Math.min(250, errorMsg.length()));
        Instant now = Instant.now();
        String newStatus;
        Instant nextRetryAt;
        if (nextRetry >= MAX_RETRIES) {
            newStatus = "FAILED";
            nextRetryAt = now;
            log.error("Outbox row requestId={} exhausted {} retries and marked FAILED: {}",
                    row.getRequestId(), MAX_RETRIES, truncated);
        } else {
            newStatus = "PENDING";
            long backoffSec = Math.min(300L, 5L * (1L << Math.min(6, nextRetry - 1)));
            nextRetryAt = now.plusSeconds(backoffSec);
            log.warn("Outbox publish failed for requestId={} (retry {}/{} in {}s): {}",
                    row.getRequestId(), nextRetry, MAX_RETRIES, backoffSec, truncated);
        }
        if (transactionTemplate != null && row.getId() != null) {
            // Conditional update prevents a slow/expired lease holder from overwriting an already-SENT row
            int updated = outboxRepository.markFailureIfProcessing(
                    row.getId(), newStatus, nextRetry, nextRetryAt, truncated, now
            );
            if (updated == 0) {
                log.info("Skipped stale failure overwrite for outbox row id={} (already finalized by sibling pod)", row.getId());
            }
        } else {
            row.setRetryCount(nextRetry);
            row.setLastError(truncated);
            row.setUpdatedAt(now);
            row.setStatus(newStatus);
            row.setNextRetryAt(nextRetryAt);
            outboxRepository.save(row);
        }
    }

    public record OutboxStats(long pending, long processing, long sent, long failed) {}
}
