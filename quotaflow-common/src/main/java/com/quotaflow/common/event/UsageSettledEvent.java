package com.quotaflow.common.event;

import java.time.Instant;

/**
 * Published to RabbitMQ after billing-service settles real token usage in Redis.
 * Consumed asynchronously by ledger-service to persist immutable usage_ledger records & trigger alerts.
 */
public record UsageSettledEvent(
        String requestId,
        Long tenantId,
        Long apiKeyId,
        String modelName,
        String channelName,
        int promptTokens,
        int completionTokens,
        int totalTokens,
        long reservedMicroUsd,
        long actualCostMicroUsd,
        long balanceAfterMicroUsd,
        long alertThresholdMicroUsd,
        long latencyMs,
        String status,
        Instant occurredAt
) {
}
