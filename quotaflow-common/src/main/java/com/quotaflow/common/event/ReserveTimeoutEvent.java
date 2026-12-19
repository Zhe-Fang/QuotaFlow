package com.quotaflow.common.event;

import java.time.Instant;

/**
 * Sent to RabbitMQ delay queue (TTL + DLX) when quota is reserved.
 * If billing-service crashes before settling, ledger-service consumes the expired event and rolls back the frozen amount.
 */
public record ReserveTimeoutEvent(
        String requestId,
        Long tenantId,
        Long apiKeyId,
        String modelName,
        long reservedMicroUsd,
        Instant reservedAt
) {
}
