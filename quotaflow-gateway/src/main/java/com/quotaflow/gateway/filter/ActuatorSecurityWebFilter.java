package com.quotaflow.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.constant.QuotaFlowConstants;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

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

        String requestId = GatewaySecuritySupport.generateRequestId();
        if (GatewaySecuritySupport.hasUnsafePathSyntax(rawPath) || GatewaySecuritySupport.hasUnsafePathSyntax(path)) {
            return GatewaySecuritySupport.writeError(
                    exchange, objectMapper, ErrorCode.BAD_REQUEST, "Malformed or unsafe actuator path", requestId);
        }

        if (isHealthProbe(path)) {
            return chain.filter(exchange);
        }

        String suppliedAdmin = exchange.getRequest().getHeaders().getFirst(QuotaFlowConstants.HEADER_ADMIN_TOKEN);
        String suppliedBearer = GatewaySecuritySupport.extractBearerToken(
                exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
        if (!GatewaySecuritySupport.isValidAdminToken(adminToken, suppliedAdmin)
                && !GatewaySecuritySupport.isValidAdminToken(adminToken, suppliedBearer)) {
            return GatewaySecuritySupport.writeError(exchange, objectMapper, ErrorCode.UNAUTHORIZED,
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
}
