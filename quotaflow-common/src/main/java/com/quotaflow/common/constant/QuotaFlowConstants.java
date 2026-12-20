package com.quotaflow.common.constant;

public final class QuotaFlowConstants {

    private QuotaFlowConstants() {
    }

    // HTTP headers propagated from Gateway to downstream services
    public static final String HEADER_REQUEST_ID = "X-Request-Id";
    public static final String HEADER_ADMIN_TOKEN = "X-Admin-Token";
    public static final String HEADER_IDEMPOTENCY_KEY = "Idempotency-Key";
    public static final String HEADER_TENANT_ID = "X-Tenant-Id";
    public static final String HEADER_API_KEY_ID = "X-Api-Key-Id";
    public static final String HEADER_RPM_LIMIT = "X-Rpm-Limit";
    public static final String HEADER_TPM_LIMIT = "X-Tpm-Limit";
    public static final String HEADER_ESTIMATED_TOKENS = "X-Estimated-Tokens";
    public static final String HEADER_ESTIMATED_PROMPT_TOKENS = "X-QuotaFlow-Estimated-Prompt-Tokens";
    public static final String HEADER_ALERT_THRESHOLD = "X-Alert-Threshold-MicroUsd";
    public static final String HEADER_COST_MICRO_USD = "X-QuotaFlow-Cost-MicroUsd";
    public static final String HEADER_BALANCE_MICRO_USD = "X-QuotaFlow-Balance-MicroUsd";
    public static final String HEADER_CHANNEL = "X-QuotaFlow-Channel";

    // SLF4J MDC keys propagated across Gateway -> OpenFeign -> Billing -> RabbitMQ -> Ledger
    public static final String MDC_REQUEST_ID = "requestId";
    public static final String MDC_TENANT_ID = "tenantId";

    // Redis key prefixes
    public static final String REDIS_API_KEY_CACHE = "qf:apikey:";
    public static final String REDIS_API_KEY_INVALIDATE_CHANNEL = "qf:pubsub:apikey:invalidate";
    public static final String REDIS_MODEL_ROUTE_CACHE = "qf:model:";
    public static final String REDIS_MODEL_ROUTE_INVALIDATE_CHANNEL = "qf:pubsub:model-route:invalidate";
    public static final String REDIS_RPM_LIMIT_PREFIX = "qf:rpm:";
    public static final String REDIS_TPM_LIMIT_PREFIX = "qf:tpm:";
    public static final String REDIS_BALANCE_PREFIX = "qf:balance:";
    public static final String REDIS_RESERVE_PREFIX = "qf:reserve:";
    public static final String REDIS_TENANT_RESERVE_ACTIVE_PREFIX = "qf:reserve:active:";
    public static final String REDIS_IDEMPOTENCY_PREFIX = "qf:idem:";
    public static final String REDIS_LOCK_BALANCE_PREFIX = "qf:lock:balance:";
    public static final String REDIS_ALERT_COOLDOWN_PREFIX = "qf:alert:cooldown:";
    public static final String REDIS_LEDGER_DEDUP_PREFIX = "qf:ledger:dedup:";
    public static final String REDIS_CHANNEL_FAIL_PREFIX = "qf:channel:fail:";
    public static final String REDIS_CHANNEL_COOLDOWN_PREFIX = "qf:channel:cooldown:";
    public static final String REDIS_CHANNEL_HALFOPEN_PREFIX = "qf:channel:halfopen:";
    public static final String REDIS_CHANNEL_PROBE_PREFIX = "qf:channel:probe:";
    public static final String REDIS_CHANNEL_OPEN_COUNT_PREFIX = "qf:channel:opencount:";
    public static final String REDIS_NULL_SENTINEL = "__NULL__";

    // RabbitMQ topology
    public static final String MQ_EVENTS_EXCHANGE = "quotaflow.events.exchange";
    public static final String MQ_USAGE_SETTLED_QUEUE = "quotaflow.usage.ledger.queue";
    public static final String MQ_USAGE_SETTLED_ROUTING_KEY = "usage.settled";

    public static final String MQ_DLQ_EXCHANGE = "quotaflow.dlq.exchange";
    public static final String MQ_USAGE_DLQ = "quotaflow.usage.dlq";
    public static final String MQ_USAGE_DLQ_ROUTING_KEY = "usage.dead";

    // Delay queue (TTL + DLX) for automatic rollback of orphaned quota reservations
    public static final String MQ_RESERVE_DELAY_EXCHANGE = "quotaflow.reserve.delay.exchange";
    public static final String MQ_RESERVE_DELAY_QUEUE = "quotaflow.reserve.delay.queue";
    public static final String MQ_RESERVE_DELAY_ROUTING_KEY = "reserve.delay";

    public static final String MQ_RESERVE_TIMEOUT_EXCHANGE = "quotaflow.reserve.timeout.exchange";
    public static final String MQ_RESERVE_TIMEOUT_QUEUE = "quotaflow.reserve.timeout.queue";
    public static final String MQ_RESERVE_TIMEOUT_ROUTING_KEY = "reserve.timeout";
    public static final String MQ_RESERVE_TIMEOUT_DLQ = "quotaflow.reserve.timeout.dlq";
    public static final String MQ_RESERVE_TIMEOUT_DLQ_ROUTING_KEY = "reserve.timeout.dead";
}
