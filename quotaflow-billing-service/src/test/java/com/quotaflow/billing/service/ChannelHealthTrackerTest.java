package com.quotaflow.billing.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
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
    @SuppressWarnings("unchecked")
    void executesAtomicFailureLuaScriptAndLogsTripOnThreshold() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), eq("3"), eq("60"), eq("30"), eq("300")))
                .thenReturn(List.of(0L, 1L, 0L, 0L))
                .thenReturn(List.of(1L, 3L, 1L, 30L));

        tracker.recordFailure(1L, "mock-primary");
        tracker.recordFailure(1L, "mock-primary");

        ArgumentCaptor<List<String>> keysCaptor = ArgumentCaptor.forClass(List.class);
        verify(redisTemplate, org.mockito.Mockito.times(2))
                .execute(any(RedisScript.class), keysCaptor.capture(), eq("3"), eq("60"), eq("30"), eq("300"));
        assertEquals(List.of(
                ChannelHealthTracker.cooldownKey(1L),
                ChannelHealthTracker.halfOpenKey(1L),
                ChannelHealthTracker.failKey(1L),
                ChannelHealthTracker.probeKey(1L),
                ChannelHealthTracker.openCountKey(1L)
        ), keysCaptor.getValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void halfOpenAllowsOnlySingleDistributedProbeAndBacksOffAtomically() {
        String coolKey = ChannelHealthTracker.cooldownKey(2L);
        String halfOpenKey = ChannelHealthTracker.halfOpenKey(2L);
        String probeKey = ChannelHealthTracker.probeKey(2L);

        when(redisTemplate.hasKey(coolKey)).thenReturn(false);
        when(redisTemplate.hasKey(halfOpenKey)).thenReturn(true);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(probeKey, "req-probe-1", Duration.ofSeconds(15))).thenReturn(true);
        when(valueOps.setIfAbsent(probeKey, "req-probe-2", Duration.ofSeconds(15))).thenReturn(false);

        assertEquals(ChannelHealthTracker.CircuitState.HALF_OPEN, tracker.getState(2L));
        assertEquals(ChannelHealthTracker.RoutePermit.ALLOW_HALF_OPEN_PROBE,
                tracker.tryAcquirePermit(2L, "mock-primary", "req-probe-1"));
        assertEquals(ChannelHealthTracker.RoutePermit.REJECT_PROBE_IN_FLIGHT,
                tracker.tryAcquirePermit(2L, "mock-primary", "req-probe-2"));

        when(redisTemplate.execute(any(RedisScript.class), anyList(), eq("3"), eq("60"), eq("30"), eq("300")))
                .thenReturn(List.of(1L, 0L, 2L, 60L));
        tracker.recordFailure(2L, "mock-primary");
        verify(redisTemplate).execute(any(RedisScript.class), anyList(), eq("3"), eq("60"), eq("30"), eq("300"));
    }

    @Test
    void reportsCooldownStatusAndClearsStateInSingleBatchDelete() {
        String coolKey = ChannelHealthTracker.cooldownKey(1L);
        when(redisTemplate.hasKey(coolKey)).thenReturn(true, false);

        assertTrue(tracker.isInCooldown(1L));
        tracker.recordSuccess(1L);
        verify(redisTemplate).delete(List.of(
                ChannelHealthTracker.failKey(1L),
                coolKey,
                ChannelHealthTracker.halfOpenKey(1L),
                ChannelHealthTracker.probeKey(1L),
                ChannelHealthTracker.openCountKey(1L)
        ));
        assertFalse(tracker.isInCooldown(1L));
    }
}
