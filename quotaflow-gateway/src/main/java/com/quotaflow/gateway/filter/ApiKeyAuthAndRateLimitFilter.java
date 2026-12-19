package com.quotaflow.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.api.ApiResponse;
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
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.regex.Pattern;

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

    private static final Pattern SAFE_REQUEST_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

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
        String existingReqId = exchange.getRequest().getHeaders().getFirst(QuotaFlowConstants.HEADER_REQUEST_ID);
        String requestId = sanitizeRequestId(existingReqId);

        // Ensure exactly ONE X-Request-Id header is written even if downstream services also set it
        exchange.getResponse().beforeCommit(() -> {
            exchange.getResponse().getHeaders().set(QuotaFlowConstants.HEADER_REQUEST_ID, requestId);
            return Mono.empty();
        });

        String rawPath = exchange.getRequest().getURI().getRawPath();
        String path = exchange.getRequest().getURI().getPath();
        if (hasUnsafePathSyntax(rawPath) || hasUnsafePathSyntax(path)) {
            return writeError(exchange, ErrorCode.BAD_REQUEST, "Malformed or unsafe request path", requestId);
        }

        if (path.startsWith("/api/")) {
            String supplied = exchange.getRequest().getHeaders().getFirst(QuotaFlowConstants.HEADER_ADMIN_TOKEN);
            if (!isValidAdminToken(supplied)) {
                return writeError(exchange, ErrorCode.UNAUTHORIZED, "Invalid or missing X-Admin-Token header", requestId);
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

        String rawKey = extractBearerToken(exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
        if (rawKey == null) {
            return writeError(exchange, ErrorCode.UNAUTHORIZED, "Missing Authorization: Bearer <qf_key> header", requestId);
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
                        return writeError(exchange, code, code.defaultMessage(), requestId);
                    }

                    // Use a server-generated unique member so clients cannot bypass RPM by repeating X-Request-Id
                    String rpmMember = UUID.randomUUID().toString();
                    return rpmRateLimiter.check(keyInfo.keyId(), keyInfo.rpmLimit(), rpmMember)
                            .flatMap(rpmDecision -> {
                                exchange.getResponse().getHeaders().set("X-RateLimit-Limit", String.valueOf(keyInfo.rpmLimit()));
                                exchange.getResponse().getHeaders().set("X-RateLimit-Remaining", String.valueOf(rpmDecision.remaining()));

                                if (!rpmDecision.allowed()) {
                                    recordRateLimitRejected("rpm");
                                    exchange.getResponse().getHeaders().set("Retry-After", "60");
                                    return writeError(
                                            exchange,
                                            ErrorCode.RATE_LIMIT_EXCEEDED,
                                            "API key exceeded RPM limit (" + keyInfo.rpmLimit() + "/min)",
                                            requestId
                                    );
                                }

                                boolean enforceTpm = tpmRateLimiter != null
                                        && keyInfo.tpmLimit() > 0
                                        && HttpMethod.POST.equals(exchange.getRequest().getMethod())
                                        && path.startsWith("/v1/chat/completions");

                                if (!enforceTpm) {
                                    return forwardVerified(exchange, chain, keyInfo, requestId, 0);
                                }

                                int estimatedTokens = tpmRateLimiter.estimatePromptTokens(exchange.getRequest());
                                return tpmRateLimiter.check(keyInfo.keyId(), keyInfo.tpmLimit(), estimatedTokens)
                                        .flatMap(tpmDecision -> {
                                            exchange.getResponse().getHeaders().set("X-RateLimit-Limit-Tokens", String.valueOf(keyInfo.tpmLimit()));
                                            exchange.getResponse().getHeaders().set("X-RateLimit-Remaining-Tokens", String.valueOf(tpmDecision.remaining()));

                                            if (!tpmDecision.allowed()) {
                                                recordRateLimitRejected("tpm");
                                                exchange.getResponse().getHeaders().set("Retry-After", "10");
                                                return writeError(
                                                        exchange,
                                                        ErrorCode.RATE_LIMIT_EXCEEDED,
                                                        "API key exceeded TPM limit (" + keyInfo.tpmLimit() + " tokens/min, estimated=" + estimatedTokens + ")",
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

    private String sanitizeRequestId(String existingReqId) {
        if (existingReqId != null) {
            String trimmed = existingReqId.trim();
            if (SAFE_REQUEST_ID_PATTERN.matcher(trimmed).matches()) {
                return trimmed;
            }
        }
        return "req-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private boolean hasUnsafePathSyntax(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        String lower = path.toLowerCase();
        return lower.contains(";")
                || lower.contains("..")
                || lower.contains("\\")
                || lower.contains("%2e")
                || lower.contains("%2f")
                || lower.contains("%3b")
                || lower.contains("%5c");
    }

    private void recordRateLimitRejected(String dimension) {
        if (meterRegistry != null) {
            meterRegistry.counter("quotaflow_gateway_ratelimit_rejected_total", "dimension", dimension).increment();
        }
    }

    private boolean isValidAdminToken(String supplied) {
        if (adminToken.isEmpty() || supplied == null || supplied.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                adminToken.getBytes(StandardCharsets.UTF_8),
                supplied.trim().getBytes(StandardCharsets.UTF_8)
        );
    }

    private String extractBearerToken(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return null;
        }
        String token = authHeader.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    private Mono<Void> writeError(ServerWebExchange exchange, ErrorCode errorCode, String message, String requestId) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatusCode.valueOf(errorCode.httpStatus()));
        response.getHeaders().set(QuotaFlowConstants.HEADER_REQUEST_ID, requestId);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] payload;
        try {
            payload = objectMapper.writeValueAsBytes(ApiResponse.fail(errorCode, message, requestId));
        } catch (Exception e) {
            payload = ("{\"code\":\"" + errorCode.code() + "\",\"message\":\"" + message + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
        }
        DataBuffer buffer = response.bufferFactory().wrap(payload);
        return response.writeWith(Mono.just(buffer));
    }
}
