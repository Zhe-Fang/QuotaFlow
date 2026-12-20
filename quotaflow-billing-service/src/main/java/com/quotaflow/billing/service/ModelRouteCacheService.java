package com.quotaflow.billing.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.quotaflow.billing.client.TenantServiceClient;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.dto.ModelRouteInfo;
import feign.FeignException;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Short-TTL Caffeine L1 cache wrapping TenantServiceClient model route & pricing lookups.
 * Evicted cross-pod in sub-second time via Redis Pub/Sub channel qf:pubsub:model-route:invalidate.
 */
@Service
public class ModelRouteCacheService {

    private static final Logger log = LoggerFactory.getLogger(ModelRouteCacheService.class);

    private final TenantServiceClient tenantServiceClient;
    private final MeterRegistry meterRegistry;
    private final boolean cacheEnabled;
    private final Cache<String, ModelRouteInfo> localCache;

    @Autowired
    public ModelRouteCacheService(
            TenantServiceClient tenantServiceClient,
            MeterRegistry meterRegistry,
            @Value("${quotaflow.route-cache.enabled:true}") boolean cacheEnabled
    ) {
        this.tenantServiceClient = tenantServiceClient;
        this.meterRegistry = meterRegistry;
        this.cacheEnabled = cacheEnabled;
        this.localCache = Caffeine.newBuilder()
                .maximumSize(256)
                .expireAfterWrite(30, TimeUnit.SECONDS)
                .build();
        log.info("Billing L1 model route cache initialized (enabled={}, ttl=30s, maxSize=256)", cacheEnabled);
    }

    public ModelRouteInfo getModelRoute(String modelName) {
        String key = normalize(modelName);
        if (cacheEnabled && key != null) {
            ModelRouteInfo cached = localCache.getIfPresent(key);
            if (cached != null) {
                recordTier("l1_hit");
                return cached;
            }
        }

        recordTier("feign_miss");
        ModelRouteInfo fetched = fetchFromTenant(modelName);
        if (cacheEnabled && key != null && fetched != null) {
            localCache.put(key, fetched);
        }
        return fetched;
    }

    public void evict(String modelOrWildcard) {
        if (modelOrWildcard == null || modelOrWildcard.isBlank() || "*".equals(modelOrWildcard.trim())) {
            localCache.invalidateAll();
            log.info("Evicted all entries from billing L1 model route cache via Redis Pub/Sub");
            return;
        }
        String key = normalize(modelOrWildcard);
        localCache.invalidate(key);
        log.info("Evicted model '{}' from billing L1 route cache via Redis Pub/Sub", key);
    }

    public boolean isCacheEnabled() {
        return cacheEnabled;
    }

    private ModelRouteInfo fetchFromTenant(String modelName) {
        try {
            return tenantServiceClient.getModelRoute(modelName);
        } catch (FeignException.NotFound e) {
            throw new QuotaFlowException(ErrorCode.MODEL_NOT_FOUND, "Model not found: " + modelName);
        } catch (FeignException e) {
            throw new QuotaFlowException(ErrorCode.INTERNAL_ERROR,
                    "Failed to query tenant-service for model " + modelName + ": HTTP " + e.status());
        }
    }

    private String normalize(String modelName) {
        return modelName == null ? null : modelName.trim().toLowerCase(Locale.ROOT);
    }

    private void recordTier(String tier) {
        if (meterRegistry != null) {
            meterRegistry.counter("quotaflow_billing_route_cache_total", "tier", tier).increment();
        }
    }
}
