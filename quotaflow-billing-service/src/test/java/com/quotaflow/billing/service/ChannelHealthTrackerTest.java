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
