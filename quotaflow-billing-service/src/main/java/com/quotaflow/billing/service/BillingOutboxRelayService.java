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
 *    (or expired PROCESSING leases from crashed pods) and stamps a 30s lease without blocking sibling pods.
 * 2) Releases DB locks before publishing to RabbitMQ over the network, avoiding DB connection-pool starvation.
 */
@Service
public class BillingOutboxRelayService {

    private static final Logger log = LoggerFactory.getLogger(BillingOutboxRelayService.class);
    private static final int MAX_RETRIES = 10;
    private static final int CLAIM_BATCH_SIZE = 50;

    private final BillingOutboxRepository outboxRepository;
    private final BillingEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final long processingLeaseSeconds;

    public BillingOutboxRelayService(
            BillingOutboxRepository outboxRepository,
            BillingEventPublisher eventPublisher,
            ObjectMapper objectMapper
    ) {
        this(outboxRepository, eventPublisher, objectMapper, null, 30L);
    }

    @Autowired
    public BillingOutboxRelayService(
            BillingOutboxRepository outboxRepository,
            BillingEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate,
            @Value("${quotaflow.outbox.processing-lease-seconds:30}") long processingLeaseSeconds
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
            eventPublisher.publishUsageSettledOrThrow(event);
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
            row.setStatus("SENT");
            row.setLastError("");
            row.setUpdatedAt(Instant.now());
            outboxRepository.save(row);
        } catch (Exception ex) {
            markFailure(row, ex.getMessage());
        }
    }

    private void markFailure(BillingOutboxEntity row, String errorMsg) {
        int nextRetry = row.getRetryCount() + 1;
        row.setRetryCount(nextRetry);
        String truncated = errorMsg == null ? "Unknown publish error"
                : errorMsg.substring(0, Math.min(250, errorMsg.length()));
        row.setLastError(truncated);
        row.setUpdatedAt(Instant.now());
        if (nextRetry >= MAX_RETRIES) {
            row.setStatus("FAILED");
            log.error("Outbox row requestId={} exhausted {} retries and marked FAILED: {}",
                    row.getRequestId(), MAX_RETRIES, truncated);
        } else {
            row.setStatus("PENDING");
            long backoffSec = Math.min(300L, 5L * (1L << Math.min(6, nextRetry - 1)));
            row.setNextRetryAt(Instant.now().plusSeconds(backoffSec));
            log.warn("Outbox publish failed for requestId={} (retry {}/{} in {}s): {}",
                    row.getRequestId(), nextRetry, MAX_RETRIES, backoffSec, truncated);
        }
        outboxRepository.save(row);
    }

    public record OutboxStats(long pending, long processing, long sent, long failed) {}
}
