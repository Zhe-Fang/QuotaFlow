package com.quotaflow.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.dto.ApiKeyVerifyResult;
import com.quotaflow.common.security.ApiKeyHashUtil;
import com.quotaflow.gateway.service.GatewayApiKeyVerifier;
import com.quotaflow.gateway.service.ReactiveRpmRateLimiter;
import com.quotaflow.gateway.service.ReactiveTpmRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real Reactive Redis integration tests for:
 * 1) Lua ZSET sliding-window RPM rate limiter
 * 2) Lua O(1) token-bucket TPM rate limiter
 * 3) Caffeine L1 + Redis L2 multi-level API key cache with Redis Pub/Sub real-time invalidation
 */
@SpringBootTest(properties = "spring.cloud.nacos.discovery.enabled=false")
class GatewayRedisRateLimiterIT {

    @Autowired
    private ReactiveRpmRateLimiter rateLimiter;

    @Autowired
    private ReactiveTpmRateLimiter tpmRateLimiter;

    @Autowired
    private GatewayApiKeyVerifier keyVerifier;

    @Autowired
    private ReactiveStringRedisTemplate reactiveRedisTemplate;

    @Autowired
    private ObjectMapper objectMapper;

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

    @Test
    void enforcesO1TokenBucketTpmLimitInRealRedis() {
        long testKeyId = 980_000L + (System.nanoTime() % 90_000L);
        int tpmCapacity = 1000;

        ReactiveTpmRateLimiter.TpmDecision first = tpmRateLimiter.check(testKeyId, tpmCapacity, 600).block();
        assertTrue(first != null && first.allowed(), "First 600 tokens should be allowed");
        assertTrue(first.remaining() <= 400 && first.remaining() >= 395);

        ReactiveTpmRateLimiter.TpmDecision second = tpmRateLimiter.check(testKeyId, tpmCapacity, 500).block();
        assertFalse(second != null && second.allowed(), "Exceeding remaining token bucket must reject");
    }

    @Test
    void l1CaffeineCacheEvictsImmediatelyOnRedisPubSubInvalidation() throws Exception {
        String rawKey = "qf_it_pubsub_" + System.nanoTime();
        String keyHash = ApiKeyHashUtil.sha256Hex(rawKey);
        String redisKey = QuotaFlowConstants.REDIS_API_KEY_CACHE + keyHash;

        ApiKeyVerifyResult seeded = new ApiKeyVerifyResult(
                true, 777L, 1L, "PubSub-Tenant", "qf_it_...sub", 60, 60_000, 1_000_000L, "ACTIVE"
        );
        reactiveRedisTemplate.opsForValue()
                .set(redisKey, objectMapper.writeValueAsString(seeded), Duration.ofMinutes(2))
                .block();

        // Populate L1 Caffeine cache from L2 Redis
        ApiKeyVerifyResult loaded = keyVerifier.verify(rawKey).block();
        assertTrue(loaded != null && loaded.valid());
        assertTrue(keyVerifier.isInL1Cache(keyHash), "Key must be cached in L1 Caffeine after L2 hit");

        // Publish invalidation broadcast (same mechanism TenantManagementService.disableApiKey uses)
        reactiveRedisTemplate.convertAndSend(QuotaFlowConstants.REDIS_API_KEY_INVALIDATE_CHANNEL, keyHash).block();

        long deadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < deadline && keyVerifier.isInL1Cache(keyHash)) {
            Thread.sleep(50);
        }
        assertFalse(keyVerifier.isInL1Cache(keyHash), "Redis Pub/Sub must evict L1 Caffeine entry in milliseconds");

        reactiveRedisTemplate.delete(redisKey).block();
    }
}
