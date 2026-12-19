package com.quotaflow.ledger.consumer;

import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.event.UsageSettledEvent;
import com.quotaflow.common.money.MicroUsd;
import com.quotaflow.ledger.entity.AlertRecordEntity;
import com.quotaflow.ledger.entity.UsageLedgerEntity;
import com.quotaflow.ledger.repository.AlertRecordRepository;
import com.quotaflow.ledger.repository.UsageLedgerRepository;
import com.rabbitmq.client.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;

/**
 * Consumes settled usage events from RabbitMQ with manual ACK, two-layer idempotency
 * (Redis fast dedup + MySQL unique request_id), low-balance alert cooldown, and DLQ routing on failure.
 */
@Component
public class UsageLedgerConsumer {

    private static final Logger log = LoggerFactory.getLogger(UsageLedgerConsumer.class);

    private final UsageLedgerRepository ledgerRepository;
    private final AlertRecordRepository alertRepository;
    private final StringRedisTemplate redisTemplate;
    private final long alertCooldownSeconds;

    public UsageLedgerConsumer(
            UsageLedgerRepository ledgerRepository,
            AlertRecordRepository alertRepository,
            StringRedisTemplate redisTemplate,
            @Value("${quotaflow.alert.cooldown-seconds:300}") long alertCooldownSeconds
    ) {
        this.ledgerRepository = ledgerRepository;
        this.alertRepository = alertRepository;
        this.redisTemplate = redisTemplate;
        this.alertCooldownSeconds = alertCooldownSeconds;
    }

    @RabbitListener(queues = QuotaFlowConstants.MQ_USAGE_SETTLED_QUEUE)
    public void onUsageSettled(
            UsageSettledEvent event,
            Channel channel,
            @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag
    ) throws IOException {
        try {
            if (event != null) {
                if (event.requestId() != null) {
                    MDC.put(QuotaFlowConstants.MDC_REQUEST_ID, event.requestId());
                }
                if (event.tenantId() != null) {
                    MDC.put(QuotaFlowConstants.MDC_TENANT_ID, String.valueOf(event.tenantId()));
                }
            }
            processEvent(event);
            channel.basicAck(deliveryTag, false);
        } catch (DataIntegrityViolationException ex) {
            if (isDuplicateKeyViolation(ex)) {
                // Layer-2 DB unique constraint caught duplicate redelivery -> safe to ACK
                log.info("Duplicate UsageSettledEvent ignored by DB unique key: requestId={}",
                        event == null ? "null" : event.requestId());
                channel.basicAck(deliveryTag, false);
            } else {
                // Non-duplicate integrity failure (e.g., data truncation / schema error): NEVER silently drop bill!
                evictRedisDedup(event);
                log.error("Non-duplicate DataIntegrityViolationException for requestId={}, routing to DLQ: {}",
                        event == null ? "null" : event.requestId(), ex.getMessage(), ex);
                channel.basicNack(deliveryTag, false, false);
            }
        } catch (Exception ex) {
            // Reject without requeue so RabbitMQ routes to dead-letter queue (quotaflow.usage.dlq)
            log.error("Failed to consume UsageSettledEvent requestId={}, routing to DLQ: {}",
                    event == null ? "null" : event.requestId(), ex.getMessage(), ex);
            channel.basicNack(deliveryTag, false, false);
        } finally {
            MDC.clear();
        }
    }

    void processEvent(UsageSettledEvent event) {
        if (event == null || event.requestId() == null || event.requestId().isBlank()) {
            throw new IllegalArgumentException("UsageSettledEvent missing requestId");
        }

        // Layer-1 fast idempotency dedup in Redis
        String dedupKey = QuotaFlowConstants.REDIS_LEDGER_DEDUP_PREFIX + event.requestId();
        Boolean firstSeen = redisTemplate.opsForValue().setIfAbsent(dedupKey, "1", Duration.ofHours(24));
        if (Boolean.FALSE.equals(firstSeen)) {
            log.info("Duplicate UsageSettledEvent ignored by Redis dedup: requestId={}", event.requestId());
            return;
        }

        UsageLedgerEntity entity = new UsageLedgerEntity();
        entity.setRequestId(event.requestId());
        entity.setTenantId(event.tenantId());
        entity.setApiKeyId(event.apiKeyId());
        entity.setModelName(event.modelName());
        entity.setChannelName(event.channelName());
        entity.setPromptTokens(event.promptTokens());
        entity.setCompletionTokens(event.completionTokens());
        entity.setTotalTokens(event.totalTokens());
        entity.setReservedMicroUsd(event.reservedMicroUsd());
        entity.setActualCostMicroUsd(event.actualCostMicroUsd());
        entity.setBalanceAfterMicroUsd(event.balanceAfterMicroUsd());
        entity.setLatencyMs(event.latencyMs());
        entity.setStatus(event.status());
        entity.setOccurredAt(event.occurredAt() != null ? event.occurredAt() : Instant.now());
        try {
            ledgerRepository.save(entity);
        } catch (DataIntegrityViolationException dup) {
            throw dup;
        } catch (RuntimeException ex) {
            // Roll back Layer-1 Redis dedup marker so DLQ replay will NOT silently drop a failed write
            try {
                redisTemplate.delete(dedupKey);
            } catch (Exception ignored) {
                // Best-effort cleanup
            }
            throw ex;
        }

        maybeEmitLowBalanceAlert(event);
    }

    private boolean isDuplicateKeyViolation(DataIntegrityViolationException ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof java.sql.SQLException sqlEx) {
                if (sqlEx.getErrorCode() == 1062) {
                    return true;
                }
            }
            String msg = cursor.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("duplicate entry")
                        || lower.contains("duplicate key")
                        || lower.contains("uk_request_id")
                        || lower.contains("unique constraint")) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private void evictRedisDedup(UsageSettledEvent event) {
        if (event == null || event.requestId() == null || event.requestId().isBlank()) {
            return;
        }
        try {
            redisTemplate.delete(QuotaFlowConstants.REDIS_LEDGER_DEDUP_PREFIX + event.requestId());
        } catch (Exception ignored) {
        }
    }

    private void maybeEmitLowBalanceAlert(UsageSettledEvent event) {
        if (event.alertThresholdMicroUsd() <= 0) {
            return;
        }
        if (event.balanceAfterMicroUsd() > event.alertThresholdMicroUsd()) {
            return;
        }
        String cooldownKey = QuotaFlowConstants.REDIS_ALERT_COOLDOWN_PREFIX + event.tenantId();
        try {
            Boolean allowed = redisTemplate.opsForValue()
                    .setIfAbsent(cooldownKey, event.requestId(), Duration.ofSeconds(alertCooldownSeconds));
            if (!Boolean.TRUE.equals(allowed)) {
                return;
            }

            AlertRecordEntity alert = new AlertRecordEntity();
            alert.setTenantId(event.tenantId());
            alert.setAlertType("LOW_BALANCE");
            alert.setBalanceMicroUsd(event.balanceAfterMicroUsd());
            alert.setThresholdMicroUsd(event.alertThresholdMicroUsd());
            alert.setMessage("Tenant " + event.tenantId() + " balance " + MicroUsd.formatUsd(event.balanceAfterMicroUsd())
                    + " dropped below threshold " + MicroUsd.formatUsd(event.alertThresholdMicroUsd()));
            alertRepository.save(alert);
            log.warn("Low balance alert emitted for tenant {}: {}", event.tenantId(), alert.getMessage());
        } catch (Exception ex) {
            // Usage ledger is already durably saved; do NOT route the bill to DLQ on auxiliary alert failure
            try {
                redisTemplate.delete(cooldownKey);
            } catch (Exception ignored) {
            }
            log.warn("Failed to emit low-balance alert for tenant {}: {}", event.tenantId(), ex.getMessage());
        }
    }
}
