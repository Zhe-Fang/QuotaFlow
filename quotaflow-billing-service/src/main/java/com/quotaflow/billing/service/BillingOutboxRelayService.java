package com.quotaflow.billing.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.billing.entity.BillingOutboxEntity;
import com.quotaflow.billing.repository.BillingOutboxRepository;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.event.UsageSettledEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/**
 * Transactional Outbox relay for UsageSettledEvent.
 * Persists every settled billing event into MySQL billing_outbox before publishing to RabbitMQ,
 * and periodically retries any PENDING entries with exponential backoff so no billing event is ever lost.
 */
@Service
public class BillingOutboxRelayService {

    private static final Logger log = LoggerFactory.getLogger(BillingOutboxRelayService.class);
    private static final int MAX_RETRIES = 10;

    private final BillingOutboxRepository outboxRepository;
    private final BillingEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;

    public BillingOutboxRelayService(
            BillingOutboxRepository outboxRepository,
            BillingEventPublisher eventPublisher,
            ObjectMapper objectMapper
    ) {
        this.outboxRepository = outboxRepository;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
    }

    public void enqueueAndPublish(UsageSettledEvent event) {
        BillingOutboxEntity row = new BillingOutboxEntity();
        row.setRequestId(event.requestId());
        row.setExchangeName(QuotaFlowConstants.MQ_EVENTS_EXCHANGE);
        row.setRoutingKey(QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY);
        row.setStatus("PENDING");
        row.setNextRetryAt(Instant.now());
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
        List<BillingOutboxEntity> dueRows = outboxRepository
                .findTop50ByStatusAndNextRetryAtLessThanEqualOrderByIdAsc("PENDING", Instant.now());
        for (BillingOutboxEntity row : dueRows) {
            try {
                UsageSettledEvent event = objectMapper.readValue(row.getPayloadJson(), UsageSettledEvent.class);
                tryPublishRow(row, event);
            } catch (Exception ex) {
                markFailure(row, "Deserialization failed: " + ex.getMessage());
            }
        }
    }

    public OutboxStats getStats() {
        return new OutboxStats(
                outboxRepository.countByStatus("PENDING"),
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
            long backoffSec = Math.min(300L, 5L * (1L << Math.min(6, nextRetry - 1)));
            row.setNextRetryAt(Instant.now().plusSeconds(backoffSec));
            log.warn("Outbox publish failed for requestId={} (retry {}/{} in {}s): {}",
                    row.getRequestId(), nextRetry, MAX_RETRIES, backoffSec, truncated);
        }
        outboxRepository.save(row);
    }

    public record OutboxStats(long pending, long sent, long failed) {}
}
