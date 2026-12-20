package com.quotaflow.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.constant.QuotaFlowConstants;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;

/**
 * WebFlux WebFilter protecting local Spring Boot Actuator endpoints on the gateway.
 * Spring Cloud Gateway GlobalFilters only run for matched proxy routes, not local WebFlux handlers.
 * Allows /actuator/health probes publicly; protects all other /actuator/** endpoints with admin credentials.
 */
@Component
public class ActuatorSecurityWebFilter implements WebFilter, Ordered {

    private final ObjectMapper objectMapper;
    private final String adminToken;

    public ActuatorSecurityWebFilter(
            ObjectMapper objectMapper,
            @Value("${quotaflow.admin.token:qf_admin_local_2026}") String adminToken
    ) {
        this.objectMapper = objectMapper;
        this.adminToken = adminToken == null ? "" : adminToken.trim();
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String rawPath = exchange.getRequest().getURI().getRawPath();
        String path = exchange.getRequest().getURI().getPath();
        if (!isActuatorPath(path) && !isActuatorPath(rawPath)) {
            return chain.filter(exchange);
        }

        String requestId = "req-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        if (hasUnsafePathSyntax(rawPath) || hasUnsafePathSyntax(path)) {
            return writeError(exchange, ErrorCode.BAD_REQUEST, "Malformed or unsafe actuator path", requestId);
        }

        if (isHealthProbe(path)) {
            return chain.filter(exchange);
        }

        String suppliedAdmin = exchange.getRequest().getHeaders().getFirst(QuotaFlowConstants.HEADER_ADMIN_TOKEN);
        String suppliedBearer = extractBearerToken(exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
        if (!isValidAdminToken(suppliedAdmin) && !isValidAdminToken(suppliedBearer)) {
            return writeError(exchange, ErrorCode.UNAUTHORIZED,
                    "Invalid or missing admin credentials for actuator endpoint", requestId);
        }

        return chain.filter(exchange);
    }

    private boolean isActuatorPath(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        String lower = path.toLowerCase();
        return lower.equals("/actuator") || lower.startsWith("/actuator/");
    }

    private boolean isHealthProbe(String path) {
        if (path == null) {
            return false;
        }
        return path.equals("/actuator/health") || path.startsWith("/actuator/health/");
    }

    private boolean hasUnsafePathSyntax(String path) {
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
