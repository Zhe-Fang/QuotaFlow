package com.quotaflow.tenant.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.dto.ApiKeyVerifyResult;
import com.quotaflow.common.dto.ModelRouteInfo;
import com.quotaflow.common.security.ApiKeyHashUtil;
import com.quotaflow.tenant.entity.ApiKeyEntity;
import com.quotaflow.tenant.entity.ModelPricingEntity;
import com.quotaflow.tenant.entity.TenantEntity;
import com.quotaflow.tenant.entity.UpstreamChannelEntity;
import com.quotaflow.tenant.repository.ApiKeyRepository;
import com.quotaflow.tenant.repository.ModelPricingRepository;
import com.quotaflow.tenant.repository.TenantRepository;
import com.quotaflow.tenant.repository.UpstreamChannelRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TenantManagementServiceTest {

    @Mock
    private TenantRepository tenantRepository;
    @Mock
    private ApiKeyRepository apiKeyRepository;
    @Mock
    private ModelPricingRepository modelPricingRepository;
    @Mock
    private UpstreamChannelRepository upstreamChannelRepository;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;

    private TenantManagementService service;

    @BeforeEach
    void setUp() {
        org.mockito.Mockito.lenient().when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        service = new TenantManagementService(
                tenantRepository,
                apiKeyRepository,
                modelPricingRepository,
                upstreamChannelRepository,
                redisTemplate,
                new ObjectMapper()
        );
    }

    @Test
    void verifyApiKeyWritesNullSentinelOnMissToPreventCachePenetration() {
        String rawKey = "qf_live_nonexistent_key";
        String hash = ApiKeyHashUtil.sha256Hex(rawKey);
        String cacheKey = QuotaFlowConstants.REDIS_API_KEY_CACHE + hash;

        when(valueOperations.get(cacheKey)).thenReturn(null);
        when(apiKeyRepository.findByKeyHash(hash)).thenReturn(Optional.empty());

        ApiKeyVerifyResult result = service.verifyApiKey(rawKey);

        assertFalse(result.valid());
        verify(valueOperations).set(eq(cacheKey), eq(QuotaFlowConstants.REDIS_NULL_SENTINEL), eq(Duration.ofSeconds(60)));
    }

    @Test
    void verifyApiKeyShortCircuitsWhenNullSentinelCached() {
        String rawKey = "qf_live_attack_random_key";
        String hash = ApiKeyHashUtil.sha256Hex(rawKey);
        String cacheKey = QuotaFlowConstants.REDIS_API_KEY_CACHE + hash;

        when(valueOperations.get(cacheKey)).thenReturn(QuotaFlowConstants.REDIS_NULL_SENTINEL);

        ApiKeyVerifyResult result = service.verifyApiKey(rawKey);

        assertFalse(result.valid());
        verify(apiKeyRepository, never()).findByKeyHash(any());
    }

    @Test
    void disableApiKeyUpdatesDatabaseAndEvictsRedisCache() {
        ApiKeyEntity entity = new ApiKeyEntity();
        entity.setId(10L);
        entity.setKeyHash("abc123hash");
        entity.setStatus("ACTIVE");

        when(apiKeyRepository.findById(10L)).thenReturn(Optional.of(entity));
        when(apiKeyRepository.save(entity)).thenReturn(entity);

        ApiKeyEntity updated = service.disableApiKey(10L);

        assertEquals("DISABLED", updated.getStatus());
        verify(redisTemplate).delete(QuotaFlowConstants.REDIS_API_KEY_CACHE + "abc123hash");
    }

    @Test
    void getModelRouteLoadsPricingAndOrderedChannelsOnCacheMiss() {
        ModelPricingEntity pricing = new ModelPricingEntity();
        pricing.setModelName("gpt-4o-mini");
        pricing.setInputPricePer1kMicroUsd(150L);
        pricing.setOutputPricePer1kMicroUsd(600L);
        pricing.setDefaultMaxTokens(1024);

        UpstreamChannelEntity primary = new UpstreamChannelEntity();
        primary.setId(1L);
        primary.setName("mock-primary");
        primary.setBaseUrl("mock://primary");
        primary.setPriority(1);
        primary.setTimeoutMs(5000);

        when(valueOperations.get(QuotaFlowConstants.REDIS_MODEL_ROUTE_CACHE + "gpt-4o-mini")).thenReturn(null);
        when(modelPricingRepository.findByModelNameAndEnabledTrue("gpt-4o-mini")).thenReturn(Optional.of(pricing));
        when(upstreamChannelRepository.findByEnabledTrueOrderByPriorityAscIdAsc()).thenReturn(List.of(primary));

        ModelRouteInfo route = service.getModelRoute("gpt-4o-mini");

        assertEquals("gpt-4o-mini", route.modelName());
        assertEquals(150L, route.inputPricePer1kMicroUsd());
        assertEquals(1, route.channels().size());
        assertTrue(route.channels().get(0).name().equals("mock-primary"));
    }

    @Test
    void getModelRouteThrowsModelNotFoundOnNullSentinel() {
        when(valueOperations.get(QuotaFlowConstants.REDIS_MODEL_ROUTE_CACHE + "unknown-model"))
                .thenReturn(QuotaFlowConstants.REDIS_NULL_SENTINEL);

        assertThrows(QuotaFlowException.class, () -> service.getModelRoute("unknown-model"));
        verify(modelPricingRepository, never()).findByModelNameAndEnabledTrue(any());
    }
}
