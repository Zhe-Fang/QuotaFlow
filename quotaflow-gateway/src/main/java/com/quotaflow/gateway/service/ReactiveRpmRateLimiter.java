package com.quotaflow.gateway.service;

import com.quotaflow.common.constant.QuotaFlowConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * Reactive Redis Lua sliding-window RPM rate limiter per API key.
 */
@Component
public class ReactiveRpmRateLimiter {

    private static final Logger log = LoggerFactory.getLogger(ReactiveRpmRateLimiter.class);
    private static final long WINDOW_MS = 60_000L;

    private final ReactiveStringRedisTemplate redisTemplate;
    private final DefaultRedisScript<List> slidingWindowScript;

    public ReactiveRpmRateLimiter(ReactiveStringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
        this.slidingWindowScript = new DefaultRedisScript<>();
        this.slidingWindowScript.setLocation(new ClassPathResource("lua/rpm_sliding_window.lua"));
        this.slidingWindowScript.setResultType(List.class);
    }

    public Mono<RateLimitDecision> check(Long apiKeyId, int rpmLimit, String requestId) {
        String key = QuotaFlowConstants.REDIS_RPM_LIMIT_PREFIX + apiKeyId;
        long nowMs = System.currentTimeMillis();
        return redisTemplate.execute(
                        slidingWindowScript,
                        List.of(key),
                        List.of(String.valueOf(nowMs), String.valueOf(WINDOW_MS), String.valueOf(rpmLimit), requestId)
                )
                .next()
                .map(raw -> {
                    int allowed = raw.size() > 0 && raw.get(0) != null ? ((Number) raw.get(0)).intValue() : 1;
                    int remaining = raw.size() > 1 && raw.get(1) != null ? ((Number) raw.get(1)).intValue() : 0;
                    return new RateLimitDecision(allowed == 1, remaining);
                })
                .onErrorResume(err -> {
                    log.warn("Redis RPM rate limiter failed for apiKeyId={}, failing open: {}", apiKeyId, err.getMessage());
                    return Mono.just(new RateLimitDecision(true, rpmLimit));
                })
                .defaultIfEmpty(new RateLimitDecision(true, rpmLimit));
    }

    public record RateLimitDecision(boolean allowed, int remaining) {}
}
