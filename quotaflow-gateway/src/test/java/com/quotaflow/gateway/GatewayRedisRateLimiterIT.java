package com.quotaflow.gateway;

import com.quotaflow.gateway.service.ReactiveRpmRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real Reactive Redis integration test for Lua ZSET sliding-window RPM rate limiter.
 */
@SpringBootTest(properties = "spring.cloud.nacos.discovery.enabled=false")
class GatewayRedisRateLimiterIT {

    @Autowired
    private ReactiveRpmRateLimiter rateLimiter;

    @Test
    void enforcesExactSlidingWindowLimitInRealRedis() {
        long testKeyId = 990_000L + (System.nanoTime() % 90_000L);
        int limit = 5;

        for (int i = 1; i <= limit; i++) {
            ReactiveRpmRateLimiter.RateLimitDecision d =
                    rateLimiter.check(testKeyId, limit, "it-rpm-" + testKeyId + "-" + i).block();
            assertTrue(d != null && d.allowed(), "Request #" + i + " should be allowed");
            assertEquals(limit - i, d.remaining());
        }

        ReactiveRpmRateLimiter.RateLimitDecision sixth =
                rateLimiter.check(testKeyId, limit, "it-rpm-" + testKeyId + "-6").block();
        assertFalse(sixth != null && sixth.allowed(), "6th request within 60s window must be rejected");
        assertEquals(0, sixth.remaining());
    }
}
