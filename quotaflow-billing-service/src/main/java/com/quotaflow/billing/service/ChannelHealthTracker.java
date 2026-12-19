package com.quotaflow.billing.service;

import com.quotaflow.common.constant.QuotaFlowConstants;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Distributed Redis-backed 3-state circuit breaker (CLOSED -> OPEN -> HALF_OPEN) for upstream LLM channels.
 *
 * Anti-thundering-herd recovery:
 * - After N failures inside the failure window, the channel trips to OPEN with exponential backoff cooldown
 *   (30s -> 60s -> 120s -> 240s -> max 300s) and writes a longer-lived HALF_OPEN marker.
 * - Once the OPEN cooldown expires, the channel enters HALF_OPEN. Only ONE request across all pods
 *   can acquire the distributed Redis SET NX probe lease; concurrent requests fail fast to backup channels.
 * - If the probe succeeds, the breaker resets to CLOSED; if it fails, it immediately re-opens with doubled cooldown.
 */
@Component
public class ChannelHealthTracker {

    private static final Logger log = LoggerFactory.getLogger(ChannelHealthTracker.class);
    private static final long MAX_COOLDOWN_SECONDS = 300L;
    private static final long PROBE_LEASE_SECONDS = 15L;

    private final StringRedisTemplate redisTemplate;
    private final int failureThreshold;
    private final long failureWindowSeconds;
    private final long cooldownSeconds;
    private final MeterRegistry meterRegistry;

    public ChannelHealthTracker(
            StringRedisTemplate redisTemplate,
            int failureThreshold,
            long failureWindowSeconds,
            long cooldownSeconds
    ) {
        this(redisTemplate, failureThreshold, failureWindowSeconds, cooldownSeconds, null);
    }

    @Autowired
    public ChannelHealthTracker(
            StringRedisTemplate redisTemplate,
            @Value("${quotaflow.channel.failure-threshold:3}") int failureThreshold,
            @Value("${quotaflow.channel.failure-window-seconds:60}") long failureWindowSeconds,
            @Value("${quotaflow.channel.cooldown-seconds:30}") long cooldownSeconds,
            MeterRegistry meterRegistry
    ) {
        this.redisTemplate = redisTemplate;
        this.failureThreshold = Math.max(1, failureThreshold);
        this.failureWindowSeconds = Math.max(5, failureWindowSeconds);
        this.cooldownSeconds = Math.max(5, cooldownSeconds);
        this.meterRegistry = meterRegistry;
    }

    public CircuitState getState(Long channelId) {
        if (channelId == null) {
            return CircuitState.CLOSED;
        }
        try {
            if (Boolean.TRUE.equals(redisTemplate.hasKey(cooldownKey(channelId)))) {
                return CircuitState.OPEN;
            }
            if (Boolean.TRUE.equals(redisTemplate.hasKey(halfOpenKey(channelId)))) {
                return CircuitState.HALF_OPEN;
            }
            return CircuitState.CLOSED;
        } catch (Exception e) {
            log.warn("Redis circuit state lookup failed for channelId={}: {}", channelId, e.getMessage());
            return CircuitState.CLOSED;
        }
    }

    public boolean isInCooldown(Long channelId) {
        return getState(channelId) == CircuitState.OPEN;
    }

    /**
     * Evaluates whether a request may route to this channel:
     * - CLOSED: always permitted.
     * - OPEN: rejected immediately (fail fast to backup channel).
     * - HALF_OPEN: acquires an exclusive distributed probe permit via Redis SET NX EX so only 1 probe runs.
     */
    public RoutePermit tryAcquirePermit(Long channelId, String requestId) {
        if (channelId == null) {
            return RoutePermit.ALLOW_CLOSED;
        }
        try {
            CircuitState state = getState(channelId);
            if (state == CircuitState.OPEN) {
                return RoutePermit.REJECT_OPEN;
            }
            if (state == CircuitState.HALF_OPEN) {
                String probeToken = (requestId == null || requestId.isBlank()) ? "probe" : requestId;
                Boolean acquired = redisTemplate.opsForValue()
                        .setIfAbsent(probeKey(channelId), probeToken, Duration.ofSeconds(PROBE_LEASE_SECONDS));
                if (Boolean.TRUE.equals(acquired)) {
                    recordTransition(String.valueOf(channelId), "HALF_OPEN_PROBE");
                    log.info("Channel id={} is HALF_OPEN -> granted single recovery probe to requestId={}",
                            channelId, probeToken);
                    return RoutePermit.ALLOW_HALF_OPEN_PROBE;
                }
                return RoutePermit.REJECT_PROBE_IN_FLIGHT;
            }
            return RoutePermit.ALLOW_CLOSED;
        } catch (Exception e) {
            log.warn("Redis permit check failed for channelId={}, failing open: {}", channelId, e.getMessage());
            return RoutePermit.ALLOW_CLOSED;
        }
    }

    public void recordFailure(Long channelId, String channelName) {
        if (channelId == null) {
            return;
        }
        try {
            CircuitState currentState = getState(channelId);
            if (currentState == CircuitState.OPEN) {
                // Already OPEN: ignore concurrent in-flight failures so they do not escalate backoff prematurely
                return;
            }
            if (currentState == CircuitState.HALF_OPEN) {
                tripOpen(channelId, channelName, "half-open recovery probe failed");
                return;
            }

            String fKey = failKey(channelId);
            Long count = redisTemplate.opsForValue().increment(fKey);
            if (count != null && count == 1L) {
                redisTemplate.expire(fKey, Duration.ofSeconds(failureWindowSeconds));
            }
            if (count != null && count >= failureThreshold) {
                tripOpen(channelId, channelName, count + " failures in " + failureWindowSeconds + "s");
            }
        } catch (Exception e) {
            log.warn("Failed to record failure for channelId={}: {}", channelId, e.getMessage());
        }
    }

    private void tripOpen(Long channelId, String channelName, String reason) {
        String ocKey = openCountKey(channelId);
        Long rawOpens = redisTemplate.opsForValue().increment(ocKey);
        long consecutiveOpens = (rawOpens != null && rawOpens > 0) ? rawOpens : 1L;
        if (rawOpens != null && rawOpens == 1L) {
            redisTemplate.expire(ocKey, Duration.ofMinutes(10));
        }

        long backoffCooldown = Math.min(
                MAX_COOLDOWN_SECONDS,
                cooldownSeconds * (1L << Math.min(4, (int) Math.max(0L, consecutiveOpens - 1L)))
        );
        long halfOpenTtl = Math.max(backoffCooldown * 4L, 120L);

        redisTemplate.opsForValue().set(cooldownKey(channelId), "1", Duration.ofSeconds(backoffCooldown));
        redisTemplate.opsForValue().set(halfOpenKey(channelId), "1", Duration.ofSeconds(halfOpenTtl));
        redisTemplate.delete(failKey(channelId));
        redisTemplate.delete(probeKey(channelId));
        recordTransition(channelName != null ? channelName : String.valueOf(channelId), "OPEN");
        log.warn("Circuit OPEN for channel '{}' (id={}): {} -> cooldown={}s (consecutiveOpens={})",
                channelName, channelId, reason, backoffCooldown, consecutiveOpens);
    }

    private void recordTransition(String channel, String toState) {
        if (meterRegistry != null) {
            meterRegistry.counter("quotaflow_circuit_breaker_transitions_total",
                    "channel", channel, "to_state", toState).increment();
        }
    }

    public void recordSuccess(Long channelId) {
        if (channelId == null) {
            return;
        }
        try {
            redisTemplate.delete(failKey(channelId));
            redisTemplate.delete(cooldownKey(channelId));
            redisTemplate.delete(halfOpenKey(channelId));
            redisTemplate.delete(probeKey(channelId));
            redisTemplate.delete(openCountKey(channelId));
        } catch (Exception e) {
            log.warn("Failed to reset health state for channelId={}: {}", channelId, e.getMessage());
        }
    }

    public static String failKey(Long channelId) {
        return QuotaFlowConstants.REDIS_CHANNEL_FAIL_PREFIX + channelId;
    }

    public static String cooldownKey(Long channelId) {
        return QuotaFlowConstants.REDIS_CHANNEL_COOLDOWN_PREFIX + channelId;
    }

    public static String halfOpenKey(Long channelId) {
        return QuotaFlowConstants.REDIS_CHANNEL_HALFOPEN_PREFIX + channelId;
    }

    public static String probeKey(Long channelId) {
        return QuotaFlowConstants.REDIS_CHANNEL_PROBE_PREFIX + channelId;
    }

    public static String openCountKey(Long channelId) {
        return QuotaFlowConstants.REDIS_CHANNEL_OPEN_COUNT_PREFIX + channelId;
    }

    public enum CircuitState {
        CLOSED, OPEN, HALF_OPEN
    }

    public enum RoutePermit {
        ALLOW_CLOSED,
        ALLOW_HALF_OPEN_PROBE,
        REJECT_OPEN,
        REJECT_PROBE_IN_FLIGHT
    }
}
