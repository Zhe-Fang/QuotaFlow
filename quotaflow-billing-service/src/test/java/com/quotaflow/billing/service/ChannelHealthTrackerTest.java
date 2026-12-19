package com.quotaflow.billing.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ChannelHealthTrackerTest {

    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;

    private ChannelHealthTracker tracker;

    @BeforeEach
    void setUp() {
        tracker = new ChannelHealthTracker(redisTemplate, 3, 60, 30);
    }

    @Test
    void tripsCooldownOnThirdFailureWithinWindow() {
        String failKey = ChannelHealthTracker.failKey(1L);
        String coolKey = ChannelHealthTracker.cooldownKey(1L);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.increment(failKey)).thenReturn(1L, 2L, 3L);

        tracker.recordFailure(1L, "mock-primary");
        verify(redisTemplate).expire(failKey, Duration.ofSeconds(60));

        tracker.recordFailure(1L, "mock-primary");
        tracker.recordFailure(1L, "mock-primary");

        verify(valueOps).set(coolKey, "1", Duration.ofSeconds(30));
        verify(redisTemplate).delete(failKey);
    }

    @Test
    void halfOpenAllowsOnlySingleDistributedProbeAndBacksOffOnFailure() {
        String coolKey = ChannelHealthTracker.cooldownKey(2L);
        String halfOpenKey = ChannelHealthTracker.halfOpenKey(2L);
        String probeKey = ChannelHealthTracker.probeKey(2L);
        String openCountKey = ChannelHealthTracker.openCountKey(2L);

        when(redisTemplate.hasKey(coolKey)).thenReturn(false);
        when(redisTemplate.hasKey(halfOpenKey)).thenReturn(true);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(probeKey, "req-probe-1", Duration.ofSeconds(15))).thenReturn(true);
        when(valueOps.setIfAbsent(probeKey, "req-probe-2", Duration.ofSeconds(15))).thenReturn(false);

        org.junit.jupiter.api.Assertions.assertEquals(
                ChannelHealthTracker.CircuitState.HALF_OPEN, tracker.getState(2L));
        org.junit.jupiter.api.Assertions.assertEquals(
                ChannelHealthTracker.RoutePermit.ALLOW_HALF_OPEN_PROBE, tracker.tryAcquirePermit(2L, "req-probe-1"));
        org.junit.jupiter.api.Assertions.assertEquals(
                ChannelHealthTracker.RoutePermit.REJECT_PROBE_IN_FLIGHT, tracker.tryAcquirePermit(2L, "req-probe-2"));

        // Probe fails on 2nd consecutive open -> cooldown doubles to 60s
        when(valueOps.increment(openCountKey)).thenReturn(2L);
        tracker.recordFailure(2L, "mock-primary");
        verify(valueOps).set(coolKey, "1", Duration.ofSeconds(60));
    }

    @Test
    void reportsCooldownStatusAndClearsOnSuccess() {
        String coolKey = ChannelHealthTracker.cooldownKey(1L);
        when(redisTemplate.hasKey(coolKey)).thenReturn(true, false);

        assertTrue(tracker.isInCooldown(1L));
        tracker.recordSuccess(1L);
        verify(redisTemplate).delete(ChannelHealthTracker.failKey(1L));
        verify(redisTemplate).delete(coolKey);
        assertFalse(tracker.isInCooldown(1L));
    }
}
