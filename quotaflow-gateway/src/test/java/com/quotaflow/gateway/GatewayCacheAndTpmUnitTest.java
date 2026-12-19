package com.quotaflow.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.dto.ApiKeyVerifyResult;
import com.quotaflow.common.security.ApiKeyHashUtil;
import com.quotaflow.gateway.service.GatewayApiKeyVerifier;
import com.quotaflow.gateway.service.ReactiveTpmRateLimiter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GatewayCacheAndTpmUnitTest {

    @Mock
    private ReactiveStringRedisTemplate redisTemplate;
    @Mock
    private ReactiveValueOperations<String, String> valueOps;

    private SimpleMeterRegistry meterRegistry;
    private GatewayApiKeyVerifier verifier;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        objectMapper = new ObjectMapper();
        verifier = new GatewayApiKeyVerifier(redisTemplate, WebClient.builder(), objectMapper, meterRegistry);
    }

    @Test
    void servesL1CaffeineHitWithoutRepeatedRedisCallsAndEvictsViaPubSubMethod() throws Exception {
        String rawKey = "qf_unit_l1_key";
        String keyHash = ApiKeyHashUtil.sha256Hex(rawKey);
        String redisKey = QuotaFlowConstants.REDIS_API_KEY_CACHE + keyHash;
        ApiKeyVerifyResult expected = new ApiKeyVerifyResult(
                true, 5L, 1L, "Core", "qf_unit...key", 60, 60_000, 1_000_000L, "ACTIVE"
        );
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(redisKey)).thenReturn(Mono.just(objectMapper.writeValueAsString(expected)));

        // 1st call -> L2 Redis hit & populates L1 Caffeine
        StepVerifier.create(verifier.verify(rawKey))
                .expectNextMatches(r -> r.valid() && r.keyId().equals(5L))
                .verifyComplete();
        assertTrue(verifier.isInL1Cache(keyHash));
        assertEquals(1L, verifier.getL1CacheSize());

        // 2nd call -> L1 Caffeine hit, Redis NOT called a second time
        StepVerifier.create(verifier.verify(rawKey))
                .expectNextMatches(r -> r.valid() && r.keyId().equals(5L))
                .verifyComplete();
        verify(valueOps, times(1)).get(redisKey);
        assertEquals(1.0, meterRegistry.counter("quotaflow_gateway_apikey_cache_total", "tier", "l1").count());
        assertEquals(1.0, meterRegistry.counter("quotaflow_gateway_apikey_cache_total", "tier", "l2").count());

        // Pub/Sub eviction removes L1 entry immediately
        verifier.evictLocal(keyHash);
        assertFalse(verifier.isInL1Cache(keyHash));
        assertEquals(1.0, meterRegistry.counter("quotaflow_gateway_apikey_cache_total", "tier", "pubsub_evict").count());
    }

    @Test
    void cachesNullSentinelInL1ToBlockRepeatedInvalidKeyPenetration() {
        String rawKey = "qf_nonexistent_attacker_key";
        String keyHash = ApiKeyHashUtil.sha256Hex(rawKey);
        String redisKey = QuotaFlowConstants.REDIS_API_KEY_CACHE + keyHash;

        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(redisKey)).thenReturn(Mono.just(QuotaFlowConstants.REDIS_NULL_SENTINEL));

        StepVerifier.create(verifier.verify(rawKey))
                .expectNextMatches(r -> !r.valid() && "INVALID".equals(r.status()))
                .verifyComplete();
        assertTrue(verifier.isInL1Cache(keyHash));

        // Second lookup served directly from L1 invalid cache
        StepVerifier.create(verifier.verify(rawKey))
                .expectNextMatches(r -> !r.valid())
                .verifyComplete();
        verify(valueOps, times(1)).get(redisKey);
    }

    @Test
    void blankApiKeyReturnsInvalidImmediately() {
        StepVerifier.create(verifier.verify("   "))
                .expectNextMatches(r -> !r.valid())
                .verifyComplete();
    }

    @Test
    void tpmEstimatorHandlesExplicitHeaderContentLengthFloorCeilingAndChunkedFallback() {
        ReactiveTpmRateLimiter tpmLimiter = new ReactiveTpmRateLimiter(redisTemplate);

        // Explicit X-Estimated-Tokens override
        MockServerHttpRequest explicit = MockServerHttpRequest.post("/v1/chat/completions")
                .header(QuotaFlowConstants.HEADER_ESTIMATED_TOKENS, "2500")
                .build();
        assertEquals(2500, tpmLimiter.estimatePromptTokens(explicit));

        // Explicit clamped to MAX (200_000)
        MockServerHttpRequest huge = MockServerHttpRequest.post("/v1/chat/completions")
                .header(QuotaFlowConstants.HEADER_ESTIMATED_TOKENS, "9999999")
                .build();
        assertEquals(200_000, tpmLimiter.estimatePromptTokens(huge));

        // Content-Length zero-copy estimation (3000 bytes -> 1000 tokens)
        MockServerHttpRequest byLen = MockServerHttpRequest.post("/v1/chat/completions")
                .header("Content-Length", "3000")
                .build();
        assertEquals(1000, tpmLimiter.estimatePromptTokens(byLen));

        // Tiny Content-Length clamped to floor 32
        MockServerHttpRequest tiny = MockServerHttpRequest.post("/v1/chat/completions")
                .header("Content-Length", "18")
                .build();
        assertEquals(32, tpmLimiter.estimatePromptTokens(tiny));

        // Missing Content-Length (chunked) falls back to 64
        MockServerHttpRequest chunked = MockServerHttpRequest.post("/v1/chat/completions").build();
        assertEquals(64, tpmLimiter.estimatePromptTokens(chunked));
    }
}
