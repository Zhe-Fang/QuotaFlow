package com.quotaflow.gateway.service;

import com.quotaflow.common.constant.QuotaFlowConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Reactive O(1) Redis Lua Token-Bucket TPM (Tokens-Per-Minute) rate limiter per API key.
 *
 * Two-stage LLM TPM control:
 * 1) Edge admission (this component): estimates prompt tokens zero-copy from Content-Length (or X-Estimated-Tokens)
 *    without buffering/deserializing large request bodies in the Gateway JVM, rejecting oversized bursts with 429.
 * 2) Post-settlement deduction (billing-service): deducts exact completion_tokens once the upstream LLM finishes.
 */
@Component
public class ReactiveTpmRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(ReactiveTpmRateLimiter.class);
    private static final int MIN_ESTIMATED_TOKENS = 32;
    private static final int DEFAULT_CHUNKED_TOKENS = 256;
    private static final int MAX_ESTIMATED_TOKENS = 200_000;

    private final ReactiveStringRedisTemplate redisTemplate;
    private final DefaultRedisScript<List> tokenBucketScript;

    public ReactiveTpmRateLimiter(ReactiveStringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.tokenBucketScript = new DefaultRedisScript<>();
        this.tokenBucketScript.setLocation(new ClassPathResource("lua/tpm_token_bucket.lua"));
        this.tokenBucketScript.setResultType(List.class);
    }

    public int estimatePromptTokens(ServerHttpRequest request) {
        // Never trust client-supplied X-Estimated-Tokens headers at the public edge (prevents TPM bypass).
        long contentLength = request.getHeaders().getContentLength();
        if (contentLength <= 0) {
            return DEFAULT_CHUNKED_TOKENS;
        }
        long estimated = Math.max(MIN_ESTIMATED_TOKENS, contentLength / 3L);
        return (int) Math.min(estimated, MAX_ESTIMATED_TOKENS);
    }

    public Mono<TpmDecision> check(Long apiKeyId, int tpmLimit, int estimatedTokens) {
        if (tpmLimit <= 0) {
            return Mono.just(new TpmDecision(true, 0, estimatedTokens));
        }
        String key = QuotaFlowConstants.REDIS_TPM_LIMIT_PREFIX + apiKeyId;
        long nowMs = System.currentTimeMillis();
        return redisTemplate.execute(
                        tokenBucketScript,
                        List.of(key),
                        List.of(
                                String.valueOf(nowMs),
                                String.valueOf(tpmLimit),
                                String.valueOf(Math.max(1, estimatedTokens)),
                                "CHECK"
                        )
                )
                .next()
                .map(raw -> {
                    int allowed = raw.size() > 0 && raw.get(0) != null ? ((Number) raw.get(0)).intValue() : 1;
                    int remaining = raw.size() > 1 && raw.get(1) != null ? ((Number) raw.get(1)).intValue() : 0;
                    return new TpmDecision(allowed == 1, remaining, estimatedTokens);
                })
                .onErrorResume(err -> {
                    log.warn("Redis TPM rate limiter failed for apiKeyId={}, failing open: {}", apiKeyId, err.getMessage());
                    return Mono.just(new TpmDecision(true, tpmLimit, estimatedTokens));
                })
                .defaultIfEmpty(new TpmDecision(true, tpmLimit, estimatedTokens));
    }

    public record TpmDecision(boolean allowed, int remaining, int estimatedTokens) {}
}
