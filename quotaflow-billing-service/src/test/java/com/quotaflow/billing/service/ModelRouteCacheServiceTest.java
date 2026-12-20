package com.quotaflow.billing.service;

import com.quotaflow.billing.client.TenantServiceClient;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.dto.ModelRouteInfo;
import feign.FeignException;
import feign.Request;
import feign.RequestTemplate;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ModelRouteCacheServiceTest {

    private static final ModelRouteInfo ROUTE = new ModelRouteInfo(
            "gpt-6.1-sol", 1500L, 6000L, 1024, List.of()
    );

    @Test
    void servesRepeatedLookupsFromL1CaffeineCache() {
        TenantServiceClient client = mock(TenantServiceClient.class);
        when(client.getModelRoute("gpt-6.1-sol")).thenReturn(ROUTE);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ModelRouteCacheService cacheService = new ModelRouteCacheService(client, registry, true);

        ModelRouteInfo first = cacheService.getModelRoute("gpt-6.1-sol");
        ModelRouteInfo second = cacheService.getModelRoute("  GPT-6.1-SOL ");

        assertEquals(ROUTE, first);
        assertEquals(ROUTE, second);
        verify(client, times(1)).getModelRoute("gpt-6.1-sol");
        assertEquals(1.0, registry.counter("quotaflow_billing_route_cache_total", "tier", "feign_miss").count());
        assertEquals(1.0, registry.counter("quotaflow_billing_route_cache_total", "tier", "l1_hit").count());
    }

    @Test
    void bypassesL1CacheWhenDisabled() {
        TenantServiceClient client = mock(TenantServiceClient.class);
        when(client.getModelRoute("gpt-6.1-sol")).thenReturn(ROUTE);
        ModelRouteCacheService cacheService = new ModelRouteCacheService(client, new SimpleMeterRegistry(), false);

        cacheService.getModelRoute("gpt-6.1-sol");
        cacheService.getModelRoute("gpt-6.1-sol");

        verify(client, times(2)).getModelRoute("gpt-6.1-sol");
    }

    @Test
    void evictsSingleModelAndWildcardEntries() {
        TenantServiceClient client = mock(TenantServiceClient.class);
        ModelRouteInfo other = new ModelRouteInfo("deepseek-flash", 150L, 450L, 1024, List.of());
        when(client.getModelRoute("gpt-6.1-sol")).thenReturn(ROUTE);
        when(client.getModelRoute("deepseek-flash")).thenReturn(other);
        ModelRouteCacheService cacheService = new ModelRouteCacheService(client, new SimpleMeterRegistry(), true);

        cacheService.getModelRoute("gpt-6.1-sol");
        cacheService.getModelRoute("deepseek-flash");

        cacheService.evict("GPT-6.1-SOL");
        cacheService.getModelRoute("gpt-6.1-sol");
        cacheService.getModelRoute("deepseek-flash");
        verify(client, times(2)).getModelRoute("gpt-6.1-sol");
        verify(client, times(1)).getModelRoute("deepseek-flash");

        cacheService.evict("*");
        cacheService.getModelRoute("deepseek-flash");
        verify(client, times(2)).getModelRoute("deepseek-flash");
    }

    @Test
    void mapsFeignNotFoundToModelNotFoundException() {
        TenantServiceClient client = mock(TenantServiceClient.class);
        Request req = Request.create(Request.HttpMethod.GET, "/internal/models/route", Map.of(), null, StandardCharsets.UTF_8, new RequestTemplate());
        when(client.getModelRoute("missing-model")).thenThrow(new FeignException.NotFound("404", req, null, null));
        ModelRouteCacheService cacheService = new ModelRouteCacheService(client, new SimpleMeterRegistry(), true);

        QuotaFlowException ex = assertThrows(QuotaFlowException.class, () -> cacheService.getModelRoute("missing-model"));
        assertEquals(ErrorCode.MODEL_NOT_FOUND, ex.errorCode());
    }
}
