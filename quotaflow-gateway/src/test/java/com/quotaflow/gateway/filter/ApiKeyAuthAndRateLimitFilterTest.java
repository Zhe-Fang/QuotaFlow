package com.quotaflow.gateway.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.dto.ApiKeyVerifyResult;
import com.quotaflow.gateway.service.GatewayApiKeyVerifier;
import com.quotaflow.gateway.service.ReactiveRpmRateLimiter;
import com.quotaflow.gateway.service.ReactiveTpmRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ApiKeyAuthAndRateLimitFilterTest {

    @Mock
    private GatewayApiKeyVerifier keyVerifier;
    @Mock
    private ReactiveRpmRateLimiter rateLimiter;
    @Mock
    private GatewayFilterChain chain;

    private ApiKeyAuthAndRateLimitFilter filter;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        filter = new ApiKeyAuthAndRateLimitFilter(keyVerifier, rateLimiter, mapper, "test-admin-secret");
    }

    @Test
    void rejectsAdminApiWithoutValidAdminToken() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/billing/wallets/1/topup").build()
        );

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        assertEquals(401, exchange.getResponse().getStatusCode().value());
        verify(chain, never()).filter(any());
    }

    @Test
    void allowsAdminApiWithValidAdminToken() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/billing/wallets")
                        .header(QuotaFlowConstants.HEADER_ADMIN_TOKEN, "test-admin-secret")
                        .build()
        );
        when(chain.filter(any())).thenReturn(Mono.empty());

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        verify(chain).filter(any());
    }

    @Test
    void rejectsMissingAuthorizationHeaderWith401() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions").build()
        );

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        assertEquals(401, exchange.getResponse().getStatusCode().value());
        verify(chain, never()).filter(any());
    }

    @Test
    void rejectsWhenRpmRateLimitExceededWith429() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer qf_live_demo")
                        .build()
        );
        when(keyVerifier.verify("qf_live_demo")).thenReturn(Mono.just(
                new ApiKeyVerifyResult(true, 2L, 2L, "Demo-Lab", "qf_live_...demo", 5, 1_000_000L, "ACTIVE")
        ));
        when(rateLimiter.check(eq(2L), eq(5), anyString()))
                .thenReturn(Mono.just(new ReactiveRpmRateLimiter.RateLimitDecision(false, 0)));

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        assertEquals(429, exchange.getResponse().getStatusCode().value());
        assertEquals("60", exchange.getResponse().getHeaders().getFirst("Retry-After"));
        verify(chain, never()).filter(any());
    }

    @Test
    void stripsSpoofedTenantHeaderAndPropagatesVerifiedIdentity() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer qf_live_datapilot")
                        .header(QuotaFlowConstants.HEADER_TENANT_ID, "999")
                        .build()
        );
        when(keyVerifier.verify("qf_live_datapilot")).thenReturn(Mono.just(
                new ApiKeyVerifyResult(true, 1L, 1L, "DataPilot-Team", "qf_live_...2026", 60, 2_000_000L, "ACTIVE")
        ));
        when(rateLimiter.check(eq(1L), eq(60), anyString()))
                .thenReturn(Mono.just(new ReactiveRpmRateLimiter.RateLimitDecision(true, 59)));
        when(chain.filter(any())).thenReturn(Mono.empty());

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        ArgumentCaptor<ServerWebExchange> captor = ArgumentCaptor.forClass(ServerWebExchange.class);
        verify(chain).filter(captor.capture());
        HttpHeaders downstreamHeaders = captor.getValue().getRequest().getHeaders();
        assertEquals("1", downstreamHeaders.getFirst(QuotaFlowConstants.HEADER_TENANT_ID));
        assertEquals("1", downstreamHeaders.getFirst(QuotaFlowConstants.HEADER_API_KEY_ID));
        assertEquals("2000000", downstreamHeaders.getFirst(QuotaFlowConstants.HEADER_ALERT_THRESHOLD));
    }

    @Test
    void rejectsWhenTpmTokenBucketExceededWith429() {
        ReactiveTpmRateLimiter tpmLimiter = org.mockito.Mockito.mock(ReactiveTpmRateLimiter.class);
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        ApiKeyAuthAndRateLimitFilter dualFilter = new ApiKeyAuthAndRateLimitFilter(
                keyVerifier, rateLimiter, tpmLimiter, mapper, null, "test-admin-secret"
        );

        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer qf_live_tpm")
                        .header(QuotaFlowConstants.HEADER_ESTIMATED_PROMPT_TOKENS, "5000")
                        .build()
        );
        when(keyVerifier.verify("qf_live_tpm")).thenReturn(Mono.just(
                new ApiKeyVerifyResult(true, 3L, 1L, "Team-A", "qf_live_...tpm", 60, 2000, 1_000_000L, "ACTIVE")
        ));
        when(tpmLimiter.estimatePromptTokens(any())).thenReturn(5000);
        when(tpmLimiter.check(3L, 2000, 5000))
                .thenReturn(Mono.just(new ReactiveTpmRateLimiter.TpmDecision(false, 1200, 5000)));

        StepVerifier.create(dualFilter.filter(exchange, chain)).verifyComplete();

        assertEquals(429, exchange.getResponse().getStatusCode().value());
        assertEquals("2000", exchange.getResponse().getHeaders().getFirst("X-RateLimit-Limit-Tokens"));
        assertEquals("1200", exchange.getResponse().getHeaders().getFirst("X-RateLimit-Remaining-Tokens"));
        assertEquals("10", exchange.getResponse().getHeaders().getFirst("Retry-After"));
        // TPM rejection must NOT consume an RPM sliding-window slot
        verify(rateLimiter, never()).check(any(), org.mockito.ArgumentMatchers.anyInt(), anyString());
        verify(chain, never()).filter(any());
    }

    @Test
    void blocksMatrixParamAndPathTraversalBypassAttemptsWith400() {
        MockServerWebExchange matrixExchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api;v=1/tenant/channels").build()
        );
        StepVerifier.create(filter.filter(matrixExchange, chain)).verifyComplete();
        assertEquals(400, matrixExchange.getResponse().getStatusCode().value());

        MockServerWebExchange traversalExchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/x/../../api/billing/wallets/1/topup").build()
        );
        StepVerifier.create(filter.filter(traversalExchange, chain)).verifyComplete();
        assertEquals(400, traversalExchange.getResponse().getStatusCode().value());

        MockServerWebExchange doubleSlashExchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(
                        org.springframework.http.HttpMethod.POST,
                        java.net.URI.create("http://localhost:8080/v1//chat/completions")
                ).build()
        );
        StepVerifier.create(filter.filter(doubleSlashExchange, chain)).verifyComplete();
        assertEquals(400, doubleSlashExchange.getResponse().getStatusCode().value());

        MockServerWebExchange dotSegmentExchange = MockServerWebExchange.from(
                MockServerHttpRequest.method(
                        org.springframework.http.HttpMethod.POST,
                        java.net.URI.create("http://localhost:8080/v1/./chat/completions")
                ).build()
        );
        StepVerifier.create(filter.filter(dotSegmentExchange, chain)).verifyComplete();
        assertEquals(400, dotSegmentExchange.getResponse().getStatusCode().value());
        verify(chain, never()).filter(any());
    }

    @Test
    void usesDistinctServerGeneratedRpmMemberEvenWhenClientRepeatsRequestId() {
        when(keyVerifier.verify("qf_live_repeat")).thenReturn(Mono.just(
                new ApiKeyVerifyResult(true, 9L, 1L, "Team-A", "qf_live_...rep", 60, 1_000_000L, "ACTIVE")
        ));
        when(rateLimiter.check(eq(9L), eq(60), anyString()))
                .thenReturn(Mono.just(new ReactiveRpmRateLimiter.RateLimitDecision(true, 59)));
        when(chain.filter(any())).thenReturn(Mono.empty());

        MockServerWebExchange e1 = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer qf_live_repeat")
                        .header(QuotaFlowConstants.HEADER_REQUEST_ID, "fixed-client-id")
                        .build()
        );
        MockServerWebExchange e2 = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer qf_live_repeat")
                        .header(QuotaFlowConstants.HEADER_REQUEST_ID, "fixed-client-id")
                        .build()
        );

        StepVerifier.create(filter.filter(e1, chain)).verifyComplete();
        StepVerifier.create(filter.filter(e2, chain)).verifyComplete();

        ArgumentCaptor<String> memberCaptor = ArgumentCaptor.forClass(String.class);
        verify(rateLimiter, org.mockito.Mockito.times(2)).check(eq(9L), eq(60), memberCaptor.capture());
        java.util.List<String> members = memberCaptor.getAllValues();
        org.junit.jupiter.api.Assertions.assertNotEquals("fixed-client-id", members.get(0));
        org.junit.jupiter.api.Assertions.assertNotEquals(members.get(0), members.get(1));
    }

    @Test
    void returns503WhenTenantServiceIsTemporarilyUnavailable() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.post("/v1/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer qf_live_any")
                        .build()
        );
        when(keyVerifier.verify("qf_live_any")).thenReturn(Mono.just(ApiKeyVerifyResult.unavailable()));

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        assertEquals(503, exchange.getResponse().getStatusCode().value());
        verify(chain, never()).filter(any());
    }
}
