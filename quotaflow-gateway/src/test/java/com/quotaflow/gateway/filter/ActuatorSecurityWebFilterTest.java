package com.quotaflow.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.quotaflow.common.constant.QuotaFlowConstants;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ActuatorSecurityWebFilterTest {

    @Mock
    private WebFilterChain chain;

    private ActuatorSecurityWebFilter filter;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        filter = new ActuatorSecurityWebFilter(mapper, "test-admin-secret");
    }

    @Test
    void passesNonActuatorPathsDirectly() {
        when(chain.filter(any())).thenReturn(Mono.empty());
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/v1/models").build()
        );

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();
        verify(chain).filter(exchange);
    }

    @Test
    void allowsActuatorHealthProbeWithoutAuth() {
        when(chain.filter(any())).thenReturn(Mono.empty());
        MockServerWebExchange health = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/health").build()
        );
        MockServerWebExchange readiness = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/health/readiness").build()
        );

        StepVerifier.create(filter.filter(health, chain)).verifyComplete();
        StepVerifier.create(filter.filter(readiness, chain)).verifyComplete();
        verify(chain, times(2)).filter(any());
    }

    @Test
    void rejectsUnauthenticatedPrometheusScrapeWith401() {
        MockServerWebExchange unauth = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/prometheus").build()
        );

        StepVerifier.create(filter.filter(unauth, chain)).verifyComplete();
        assertEquals(401, unauth.getResponse().getStatusCode().value());
        verify(chain, never()).filter(any());
    }

    @Test
    void allowsPrometheusWithAdminHeaderOrBearerToken() {
        when(chain.filter(any())).thenReturn(Mono.empty());

        MockServerWebExchange withAdminHeader = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/prometheus")
                        .header(QuotaFlowConstants.HEADER_ADMIN_TOKEN, "test-admin-secret")
                        .build()
        );
        MockServerWebExchange withBearer = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/prometheus")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer test-admin-secret")
                        .build()
        );

        StepVerifier.create(filter.filter(withAdminHeader, chain)).verifyComplete();
        StepVerifier.create(filter.filter(withBearer, chain)).verifyComplete();
        verify(chain, times(2)).filter(any());
    }

    @Test
    void rejectsUnsafeActuatorPathSyntaxWith400() {
        MockServerWebExchange traversal = MockServerWebExchange.from(
                MockServerHttpRequest.get("/actuator/health/../prometheus").build()
        );

        StepVerifier.create(filter.filter(traversal, chain)).verifyComplete();
        assertEquals(400, traversal.getResponse().getStatusCode().value());
        verify(chain, never()).filter(any());
    }
}
