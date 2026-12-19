package com.quotaflow.billing.service;

import com.quotaflow.common.constant.QuotaFlowConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Redis-backed circuit-breaker cooldown tracker for upstream LLM channels.
 * If a channel fails N times within the failure window, it enters a temporary cooldown
 * so traffic fails over immediately without repeatedly hitting a dead upstream.
 */
@Component
public class ChannelHealthTracker {

    private static final Logger log = LoggerFactory.getLogger(ChannelHealthTracker.class);

    private final StringRedisTemplate redisTemplate;
    private final int failureThreshold;
    private final long failureWindowSeconds;
    private final long cooldownSeconds;

    public ChannelHealthTracker(
            StringRedisTemplate redisTemplate,
            @Value("${quotaflow.channel.failure-threshold:3}") int failureThreshold,
            @Value("${quotaflow.channel.failure-window-seconds:60}") long failureWindowSeconds,
            @Value("${quotaflow.channel.cooldown-seconds:30}") long cooldownSeconds
    ) {
        this.redisTemplate = redisTemplate;
        this.failureThreshold = Math.max(1, failureThreshold);
        this.failureWindowSeconds = Math.max(5, failureWindowSeconds);
        this.cooldownSeconds = Math.max(5, cooldownSeconds);
    }

    public boolean isInCooldown(Long channelId) {
        if (channelId == null) {
            return false;
        }
        try {
            return Boolean.TRUE.equals(redisTemplate.hasKey(cooldownKey(channelId)));
        } catch (Exception e) {
            log.warn("Redis cooldown lookup failed for channelId={}: {}", channelId, e.getMessage());
            return false;
        }
    }

    public void recordFailure(Long channelId, String channelName) {
        if (channelId == null) {
            return;
        }
        try {
            String fKey = failKey(channelId);
            Long count = redisTemplate.opsForValue().increment(fKey);
            if (count != null && count == 1L) {
                redisTemplate.expire(fKey, Duration.ofSeconds(failureWindowSeconds));
            }
            if (count != null && count >= failureThreshold) {
                redisTemplate.opsForValue().set(cooldownKey(channelId), "1", Duration.ofSeconds(cooldownSeconds));
                redisTemplate.delete(fKey);
                log.warn("Channel '{}' (id={}) reached {} failures in {}s -> entered {}s cooldown",
                        channelName, channelId, count, failureWindowSeconds, cooldownSeconds);
            }
        } catch (Exception e) {
            log.warn("Failed to record failure for channelId={}: {}", channelId, e.getMessage());
        }
    }

    public void recordSuccess(Long channelId) {
        if (channelId == null) {
            return;
        }
        try {
            redisTemplate.delete(failKey(channelId));
            redisTemplate.delete(cooldownKey(channelId));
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
}
