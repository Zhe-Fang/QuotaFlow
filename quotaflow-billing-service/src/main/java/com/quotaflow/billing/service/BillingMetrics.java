package com.quotaflow.billing.service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * Custom Micrometer/Prometheus Golden Signals for QuotaFlow Billing & Proxy pipeline.
 * Exposed via GET /actuator/prometheus for production alerting and Grafana dashboards.
 */
@Component
public class BillingMetrics {

    private final MeterRegistry registry;

    public BillingMetrics(MeterRegistry registry, BillingOutboxRelayService outboxRelayService) {
        this.registry = registry;
        Gauge.builder("quotaflow_outbox_pending", outboxRelayService, svc -> svc.getStats().pending())
                .description("Number of PENDING transactional outbox events awaiting RabbitMQ relay")
                .register(registry);
        Gauge.builder("quotaflow_outbox_failed", outboxRelayService, svc -> svc.getStats().failed())
                .description("Number of FAILED outbox events that exhausted retries")
                .register(registry);
    }

    public void recordSettlement(
            String model,
            String channel,
            String status,
            long latencyMs,
            int promptTokens,
            int completionTokens,
            long actualCostMicroUsd,
            boolean partialDisconnect
    ) {
        String safeModel = model != null ? model : "unknown";
        String safeChannel = channel != null ? channel : "unknown";
        String safeStatus = status != null ? status : "SUCCEEDED";

        registry.counter("quotaflow_chat_requests_total",
                "model", safeModel, "channel", safeChannel, "status", safeStatus).increment();

        Timer.builder("quotaflow_upstream_latency_seconds")
                .description("End-to-end chat completion proxy latency")
                .tag("model", safeModel)
                .tag("channel", safeChannel)
                .tag("status", safeStatus)
                .publishPercentileHistogram()
                .register(registry)
                .record(Math.max(0L, latencyMs), TimeUnit.MILLISECONDS);

        if (promptTokens > 0) {
            registry.counter("quotaflow_tokens_total", "model", safeModel, "type", "prompt").increment(promptTokens);
        }
        if (completionTokens > 0) {
            registry.counter("quotaflow_tokens_total", "model", safeModel, "type", "completion").increment(completionTokens);
        }
        if (actualCostMicroUsd > 0) {
            registry.counter("quotaflow_spend_micro_usd_total", "model", safeModel).increment(actualCostMicroUsd);
        }
        if (partialDisconnect && actualCostMicroUsd > 0) {
            registry.counter("quotaflow_partial_disconnect_protected_micro_usd_total", "model", safeModel)
                    .increment(actualCostMicroUsd);
        }
    }

    public void recordQuotaRejected(String model) {
        registry.counter("quotaflow_chat_requests_total",
                "model", model != null ? model : "unknown",
                "channel", "none",
                "status", "REJECTED_QUOTA").increment();
    }

    public void recordUpstreamFailure(String model) {
        registry.counter("quotaflow_chat_requests_total",
                "model", model != null ? model : "unknown",
                "channel", "none",
                "status", "FAILED_UPSTREAM").increment();
    }
}
