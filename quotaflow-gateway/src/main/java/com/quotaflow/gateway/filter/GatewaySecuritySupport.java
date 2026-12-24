package com.quotaflow.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.constant.QuotaFlowConstants;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/**
 * Shared edge security helpers for Gateway WebFlux filters (Actuator and proxy routes).
 */
final class GatewaySecuritySupport {

    private GatewaySecuritySupport() {
    }

    static String generateRequestId() {
        return "req-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    static boolean hasUnsafePathSyntax(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        String lower = path.toLowerCase();
        return lower.contains(";")
                || lower.contains("..")
                || lower.contains("//")
                || lower.contains("/./")
                || lower.endsWith("/.")
                || lower.contains("\\")
                || lower.contains("%2e")
                || lower.contains("%2f")
                || lower.contains("%3b")
                || lower.contains("%5c");
    }

    static boolean isValidAdminToken(String expectedToken, String supplied) {
        if (expectedToken == null || expectedToken.isEmpty() || supplied == null || supplied.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                expectedToken.getBytes(StandardCharsets.UTF_8),
                supplied.trim().getBytes(StandardCharsets.UTF_8)
        );
    }

    static String extractBearerToken(String authHeader) {
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return null;
        }
        String token = authHeader.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    static Mono<Void> writeError(
            ServerWebExchange exchange,
            ObjectMapper objectMapper,
            ErrorCode errorCode,
            String message,
            String requestId
    ) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatusCode.valueOf(errorCode.httpStatus()));
        response.getHeaders().set(QuotaFlowConstants.HEADER_REQUEST_ID, requestId);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] payload;
        try {
            payload = objectMapper.writeValueAsBytes(ApiResponse.fail(errorCode, message, requestId));
        } catch (Exception e) {
            payload = ("{\"code\":\"" + errorCode.code() + "\",\"message\":\"Request failed\"}")
                    .getBytes(StandardCharsets.UTF_8);
        }
        DataBuffer buffer = response.bufferFactory().wrap(payload);
        return response.writeWith(Mono.just(buffer));
    }
}
