package com.quotaflow.gateway.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.dto.ApiKeyVerifyResult;
import com.quotaflow.common.security.ApiKeyHashUtil;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Multi-level API key verifier at the Gateway edge:
 * - L1: Bounded Caffeine in-process cache (sub-microsecond, random jittered TTL to prevent cache avalanche).
 * - L2: Reactive Redis shared cache (with null sentinel anti-penetration).
 * - L3: tenant-service over Nacos LoadBalancer.
 * - Consistency: Subscribes to Redis Pub/Sub invalidation channel (qf:pubsub:apikey:invalidate) so revoking
 *   a key evicts L1 across all Gateway replicas within milliseconds.
 */
@Component
public class GatewayApiKeyVerifier {

    private static final Logger log = LoggerFactory.getLogger(GatewayApiKeyVerifier.class);
    private static final long L1_VALID_BASE_SEC = 30L;
    private static final long L1_INVALID_BASE_SEC = 10L;

    private final ReactiveStringRedisTemplate redisTemplate;
    private final WebClient webClient;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final Cache<String, ApiKeyVerifyResult> l1Cache;
    private final ConcurrentHashMap<String, Mono<ApiKeyVerifyResult>> inFlightL3 = new ConcurrentHashMap<>();

    public GatewayApiKeyVerifier(
            ReactiveStringRedisTemplate redisTemplate,
            WebClient.Builder loadBalancedWebClientBuilder,
            ObjectMapper objectMapper
    ) {
        this(redisTemplate, loadBalancedWebClientBuilder, objectMapper, null);
    }

    @Autowired
    public GatewayApiKeyVerifier(
            ReactiveStringRedisTemplate redisTemplate,
            WebClient.Builder loadBalancedWebClientBuilder,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.redisTemplate = redisTemplate;
        this.webClient = loadBalancedWebClientBuilder.build();
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        this.l1Cache = Caffeine.newBuilder()
                .maximumSize(10_000)
                .expireAfter(new Expiry<String, ApiKeyVerifyResult>() {
                    @Override
                    public long expireAfterCreate(String key, ApiKeyVerifyResult value, long currentTime) {
                        long baseSec = value.valid() ? L1_VALID_BASE_SEC : L1_INVALID_BASE_SEC;
                        long jitterSec = ThreadLocalRandom.current().nextLong(0, value.valid() ? 11L : 6L);
                        return TimeUnit.SECONDS.toNanos(baseSec + jitterSec);
                    }

                    @Override
                    public long expireAfterUpdate(String key, ApiKeyVerifyResult value, long currentTime, long currentDuration) {
                        return expireAfterCreate(key, value, currentTime);
                    }

                    @Override
                    public long expireAfterRead(String key, ApiKeyVerifyResult value, long currentTime, long currentDuration) {
                        return currentDuration;
                    }
                })
                .build();
    }

    public Mono<ApiKeyVerifyResult> verify(String rawApiKey) {
        if (rawApiKey == null || rawApiKey.isBlank()) {
            return Mono.just(ApiKeyVerifyResult.invalid());
        }
        String trimmed = rawApiKey.trim();
        String keyHash = ApiKeyHashUtil.sha256Hex(trimmed);

        // L1 Caffeine hit (zero network RTT)
        ApiKeyVerifyResult l1Hit = l1Cache.getIfPresent(keyHash);
        if (l1Hit != null) {
            recordTierMetric("l1");
            return Mono.just(l1Hit);
        }

        // L2 Reactive Redis lookup
        String cacheKey = QuotaFlowConstants.REDIS_API_KEY_CACHE + keyHash;
        return redisTemplate.opsForValue().get(cacheKey)
                .onErrorResume(err -> {
                    log.warn("Gateway Redis L2 lookup failed, falling back to tenant-service: {}", err.getMessage());
                    return Mono.empty();
                })
                .flatMap(cached -> {
                    if (QuotaFlowConstants.REDIS_NULL_SENTINEL.equals(cached)) {
                        ApiKeyVerifyResult invalid = ApiKeyVerifyResult.invalid();
                        l1Cache.put(keyHash, invalid);
                        recordTierMetric("l2");
                        return Mono.just(invalid);
                    }
                    try {
                        ApiKeyVerifyResult parsed = objectMapper.readValue(cached, ApiKeyVerifyResult.class);
                        l1Cache.put(keyHash, parsed);
                        recordTierMetric("l2");
                        return Mono.just(parsed);
                    } catch (Exception e) {
                        log.warn("Corrupted Gateway L2 API key cache for hash {}, evicting: {}",
                                keyHash.length() > 12 ? keyHash.substring(0, 12) + "..." : keyHash, e.getMessage());
                        return redisTemplate.delete(cacheKey)
                                .onErrorResume(delErr -> Mono.just(0L))
                                .then(Mono.empty());
                    }
                })
                .switchIfEmpty(Mono.defer(() -> callTenantServiceCoalesced(trimmed, keyHash)));
    }

    /**
     * Evicts an API key hash from this instance's L1 Caffeine cache (invoked by Redis Pub/Sub listener).
     */
    public void evictLocal(String keyHash) {
        if (keyHash == null || keyHash.isBlank()) {
            return;
        }
        l1Cache.invalidate(keyHash.trim());
        recordTierMetric("pubsub_evict");
        log.info("Evicted API key hash {} from Gateway L1 Caffeine cache via Redis Pub/Sub",
                keyHash.length() > 12 ? keyHash.substring(0, 12) + "..." : keyHash);
    }

    public long getL1CacheSize() {
        l1Cache.cleanUp();
        return l1Cache.estimatedSize();
    }

    public boolean isInL1Cache(String keyHash) {
        return l1Cache.getIfPresent(keyHash) != null;
    }

    private Mono<ApiKeyVerifyResult> callTenantServiceCoalesced(String rawApiKey, String keyHash) {
        return inFlightL3.computeIfAbsent(keyHash, k ->
                callTenantService(rawApiKey, k)
                        .doFinally(signal -> inFlightL3.remove(k))
                        .cache()
        );
    }

    private Mono<ApiKeyVerifyResult> callTenantService(String rawApiKey, String keyHash) {
        recordTierMetric("l3");
        return webClient.post()
                .uri("http://quotaflow-tenant-service/internal/apikeys/verify")
                .bodyValue(Map.of("rawApiKey", rawApiKey))
                .retrieve()
                .bodyToMono(ApiKeyVerifyResult.class)
                .doOnNext(result -> {
                    if (result != null && !"SERVICE_UNAVAILABLE".equalsIgnoreCase(result.status())) {
                        l1Cache.put(keyHash, result);
                    }
                })
                .onErrorResume(err -> {
                    log.error("Failed to verify API key against tenant-service (transient): {}", err.getMessage());
                    return Mono.just(ApiKeyVerifyResult.unavailable());
                });
    }

    private void recordTierMetric(String tier) {
        if (meterRegistry != null) {
            meterRegistry.counter("quotaflow_gateway_apikey_cache_total", "tier", tier).increment();
        }
    }
}
