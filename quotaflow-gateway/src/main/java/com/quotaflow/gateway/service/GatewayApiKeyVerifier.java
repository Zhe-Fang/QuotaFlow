package com.quotaflow.gateway.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.dto.ApiKeyVerifyResult;
import com.quotaflow.common.security.ApiKeyHashUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.Map;

/**
 * Verifies API Keys at the edge: hits Reactive Redis cache first, falls back to tenant-service over Nacos LB.
 */
@Component
public class GatewayApiKeyVerifier {

    private static final Logger log = LoggerFactory.getLogger(GatewayApiKeyVerifier.class);

    private final ReactiveStringRedisTemplate redisTemplate;
    private final WebClient webClient;
    private final ObjectMapper objectMapper;

    public GatewayApiKeyVerifier(
            ReactiveStringRedisTemplate redisTemplate,
            WebClient.Builder loadBalancedWebClientBuilder,
            ObjectMapper objectMapper
    ) {
        this.redisTemplate = redisTemplate;
        this.webClient = loadBalancedWebClientBuilder.build();
        this.objectMapper = objectMapper;
    }

    public Mono<ApiKeyVerifyResult> verify(String rawApiKey) {
        if (rawApiKey == null || rawApiKey.isBlank()) {
            return Mono.just(ApiKeyVerifyResult.invalid());
        }
        String keyHash = ApiKeyHashUtil.sha256Hex(rawApiKey.trim());
        String cacheKey = QuotaFlowConstants.REDIS_API_KEY_CACHE + keyHash;

        return redisTemplate.opsForValue().get(cacheKey)
                .onErrorResume(err -> {
                    log.warn("Gateway Redis cache lookup failed, falling back to tenant-service: {}", err.getMessage());
                    return Mono.empty();
                })
                .flatMap(cached -> {
                    if (QuotaFlowConstants.REDIS_NULL_SENTINEL.equals(cached)) {
                        return Mono.just(ApiKeyVerifyResult.invalid());
                    }
                    try {
                        return Mono.just(objectMapper.readValue(cached, ApiKeyVerifyResult.class));
                    } catch (Exception e) {
                        return Mono.empty();
                    }
                })
                .switchIfEmpty(Mono.defer(() -> callTenantService(rawApiKey.trim())));
    }

    private Mono<ApiKeyVerifyResult> callTenantService(String rawApiKey) {
        return webClient.post()
                .uri("http://quotaflow-tenant-service/internal/apikeys/verify")
                .bodyValue(Map.of("rawApiKey", rawApiKey))
                .retrieve()
                .bodyToMono(ApiKeyVerifyResult.class)
                .onErrorResume(err -> {
                    log.error("Failed to verify API key against tenant-service: {}", err.getMessage());
                    return Mono.just(ApiKeyVerifyResult.invalid());
                });
    }
}
