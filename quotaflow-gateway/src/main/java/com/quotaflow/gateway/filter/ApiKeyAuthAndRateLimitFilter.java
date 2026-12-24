package com.quotaflow.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.dto.ApiKeyVerifyResult;
import com.quotaflow.gateway.service.GatewayApiKeyVerifier;
import com.quotaflow.gateway.service.ReactiveRpmRateLimiter;
import com.quotaflow.gateway.service.ReactiveTpmRateLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * Edge security & dual-dimension traffic filter:
 * 1) Injects X-Request-Id on every request.
 * 2) Protects /api/** management routes with constant-time X-Admin-Token validation.
 * 3) For /v1/** OpenAI proxy routes: validates Bearer API Key (L1 Caffeine -> L2 Redis -> L3 Tenant),
 *    enforces dual Redis Lua RPM (sliding window) + TPM (token bucket) rate limiting,
 *    strips spoofable identity headers, and propagates verified tenant headers downstream.
 */
@Component
public class ApiKeyAuthAndRateLimitFilter implements GlobalFilter, Ordered {

    private final GatewayApiKeyVerifier keyVerifier;
    private final ReactiveRpmRateLimiter rpmRateLimiter;
    private final ReactiveTpmRateLimiter tpmRateLimiter;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final String adminToken;

    public ApiKeyAuthAndRateLimitFilter(
            GatewayApiKeyVerifier keyVerifier,
            ReactiveRpmRateLimiter rpmRateLimiter,
            ObjectMapper objectMapper,
            String adminToken
    ) {
        this(keyVerifier, rpmRateLimiter, null, objectMapper, null, adminToken);
    }

    @Autowired
    public ApiKeyAuthAndRateLimitFilter(
            GatewayApiKeyVerifier keyVerifier,
            ReactiveRpmRateLimiter rpmRateLimiter,
            ReactiveTpmRateLimiter tpmRateLimiter,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            @Value("${quotaflow.admin.token:qf_admin_local_2026}") String adminToken
    ) {
        this.keyVerifier = keyVerifier;
        this.rpmRateLimiter = rpmRateLimiter;
        this.tpmRateLimiter = tpmRateLimiter;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        this.adminToken = adminToken == null ? "" : adminToken.trim();
    }

    @Override
    public int getOrder() {
        return -100;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        // Always generate a server-side unique requestId so external callers cannot collide or reuse ledger keys
        String requestId = GatewaySecuritySupport.generateRequestId();

        // Ensure exactly ONE X-Request-Id header is written even if downstream services also set it
        exchange.getResponse().beforeCommit(() -> {
            exchange.getResponse().getHeaders().set(QuotaFlowConstants.HEADER_REQUEST_ID, requestId);
            return Mono.empty();
        });

        String rawPath = exchange.getRequest().getURI().getRawPath();
        String path = exchange.getRequest().getURI().getPath();
        if (GatewaySecuritySupport.hasUnsafePathSyntax(rawPath) || GatewaySecuritySupport.hasUnsafePathSyntax(path)) {
            return GatewaySecuritySupport.writeError(
                    exchange, objectMapper, ErrorCode.BAD_REQUEST, "Malformed or unsafe request path", requestId);
        }

        if (path.startsWith("/api/")) {
            String supplied = exchange.getRequest().getHeaders().getFirst(QuotaFlowConstants.HEADER_ADMIN_TOKEN);
            if (!GatewaySecuritySupport.isValidAdminToken(adminToken, supplied)) {
                return GatewaySecuritySupport.writeError(
                        exchange, objectMapper, ErrorCode.UNAUTHORIZED, "Invalid or missing X-Admin-Token header", requestId);
            }
            ServerHttpRequest mutated = exchange.getRequest().mutate()
                    .headers(headers -> {
                        stripInternalHeaders(headers);
                        headers.set(QuotaFlowConstants.HEADER_REQUEST_ID, requestId);
                    })
                    .build();
            return chain.filter(exchange.mutate().request(mutated).build());
        }

        if (!path.startsWith("/v1/")) {
            ServerHttpRequest mutated = exchange.getRequest().mutate()
                    .headers(headers -> {
                        stripInternalHeaders(headers);
                        headers.set(QuotaFlowConstants.HEADER_REQUEST_ID, requestId);
                    })
                    .build();
            return chain.filter(exchange.mutate().request(mutated).build());
        }

        String rawKey = GatewaySecuritySupport.extractBearerToken(
                exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
        if (rawKey == null) {
            return GatewaySecuritySupport.writeError(
                    exchange, objectMapper, ErrorCode.UNAUTHORIZED, "Missing Authorization: Bearer <qf_key> header", requestId);
        }

        return keyVerifier.verify(rawKey)
                .flatMap(keyInfo -> {
                    if (!keyInfo.valid()) {
                        ErrorCode code;
                        if ("SERVICE_UNAVAILABLE".equalsIgnoreCase(keyInfo.status())) {
                            code = ErrorCode.SERVICE_UNAVAILABLE;
                        } else if ("DISABLED".equalsIgnoreCase(keyInfo.status())) {
                            code = ErrorCode.API_KEY_DISABLED;
                        } else {
                            code = ErrorCode.API_KEY_INVALID;
                        }
                        return GatewaySecuritySupport.writeError(exchange, objectMapper, code, code.defaultMessage(), requestId);
                    }

                    boolean enforceTpm = tpmRateLimiter != null
                            && keyInfo.tpmLimit() > 0
                            && HttpMethod.POST.equals(exchange.getRequest().getMethod())
                            && path.startsWith("/v1/chat/completions");

                    // Evaluate TPM before committing RPM ZADD so TPM-rejected requests do not burn a 60s RPM slot
                    Mono<Integer> tpmGate = enforceTpm
                            ? Mono.defer(() -> {
                                int estimatedTokens = tpmRateLimiter.estimatePromptTokens(exchange.getRequest());
                                return tpmRateLimiter.check(keyInfo.keyId(), keyInfo.tpmLimit(), estimatedTokens)
                                        .flatMap(tpmDecision -> {
                                            exchange.getResponse().getHeaders().set("X-RateLimit-Limit-Tokens", String.valueOf(keyInfo.tpmLimit()));
                                            exchange.getResponse().getHeaders().set("X-RateLimit-Remaining-Tokens", String.valueOf(tpmDecision.remaining()));
                                            if (!tpmDecision.allowed()) {
                                                recordRateLimitRejected("tpm");
                                                exchange.getResponse().getHeaders().set("Retry-After", "10");
                                                return GatewaySecuritySupport.writeError(
                                                        exchange,
                                                        objectMapper,
                                                        ErrorCode.RATE_LIMIT_EXCEEDED,
                                                        "API key exceeded TPM limit (" + keyInfo.tpmLimit() + " tokens/min, estimated=" + estimatedTokens + ")",
                                                        requestId
                                                ).then(Mono.empty());
                                            }
                                            return Mono.just(estimatedTokens);
                                        });
                            })
                            : Mono.just(0);

                    return tpmGate.flatMap(estimatedTokens -> {
                        // Use a server-generated unique member so clients cannot bypass RPM by repeating X-Request-Id
                        String rpmMember = UUID.randomUUID().toString();
                        return rpmRateLimiter.check(keyInfo.keyId(), keyInfo.rpmLimit(), rpmMember)
                                .flatMap(rpmDecision -> {
                                    exchange.getResponse().getHeaders().set("X-RateLimit-Limit", String.valueOf(keyInfo.rpmLimit()));
                                    exchange.getResponse().getHeaders().set("X-RateLimit-Remaining", String.valueOf(rpmDecision.remaining()));

                                    if (!rpmDecision.allowed()) {
                                        recordRateLimitRejected("rpm");
                                        exchange.getResponse().getHeaders().set("Retry-After", "60");
                                        return GatewaySecuritySupport.writeError(
                                                exchange,
                                                objectMapper,
                                                ErrorCode.RATE_LIMIT_EXCEEDED,
                                                "API key exceeded RPM limit (" + keyInfo.rpmLimit() + "/min)",
                                                requestId
                                        );
                                    }
                                    return forwardVerified(exchange, chain, keyInfo, requestId, estimatedTokens);
                                });
                    });
                });
    }

    private Mono<Void> forwardVerified(
            ServerWebExchange exchange,
            GatewayFilterChain chain,
            ApiKeyVerifyResult keyInfo,
            String requestId,
            int estimatedPromptTokens
    ) {
        // Strip spoofable identity headers before injecting verified tenant metadata
        ServerHttpRequest downstreamReq = exchange.getRequest().mutate()
                .headers(headers -> {
                    stripInternalHeaders(headers);
                    headers.set(QuotaFlowConstants.HEADER_REQUEST_ID, requestId);
                    headers.set(QuotaFlowConstants.HEADER_TENANT_ID, String.valueOf(keyInfo.tenantId()));
                    headers.set(QuotaFlowConstants.HEADER_API_KEY_ID, String.valueOf(keyInfo.keyId()));
                    headers.set(QuotaFlowConstants.HEADER_RPM_LIMIT, String.valueOf(keyInfo.rpmLimit()));
                    headers.set(QuotaFlowConstants.HEADER_TPM_LIMIT, String.valueOf(keyInfo.tpmLimit()));
                    headers.set(QuotaFlowConstants.HEADER_ESTIMATED_PROMPT_TOKENS, String.valueOf(Math.max(0, estimatedPromptTokens)));
                    headers.set(QuotaFlowConstants.HEADER_ALERT_THRESHOLD, String.valueOf(keyInfo.alertThresholdMicroUsd()));
                })
                .build();
        return chain.filter(exchange.mutate().request(downstreamReq).build());
    }

    private void stripInternalHeaders(HttpHeaders headers) {
        headers.remove(QuotaFlowConstants.HEADER_TENANT_ID);
        headers.remove(QuotaFlowConstants.HEADER_API_KEY_ID);
        headers.remove(QuotaFlowConstants.HEADER_RPM_LIMIT);
        headers.remove(QuotaFlowConstants.HEADER_TPM_LIMIT);
        headers.remove(QuotaFlowConstants.HEADER_ESTIMATED_PROMPT_TOKENS);
        headers.remove(QuotaFlowConstants.HEADER_ALERT_THRESHOLD);
    }

    private void recordRateLimitRejected(String dimension) {
        if (meterRegistry != null) {
            meterRegistry.counter("quotaflow_gateway_ratelimit_rejected_total", "dimension", dimension).increment();
        }
    }
}
