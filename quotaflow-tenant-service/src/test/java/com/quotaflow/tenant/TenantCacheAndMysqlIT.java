package com.quotaflow.tenant;

import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.dto.ApiKeyVerifyResult;
import com.quotaflow.common.security.ApiKeyHashUtil;
import com.quotaflow.tenant.entity.TenantEntity;
import com.quotaflow.tenant.service.TenantManagementService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real MySQL + Flyway + Real Redis integration test for Cache Aside, anti-penetration, and eviction.
 */
@SpringBootTest(properties = "spring.cloud.nacos.discovery.enabled=false")
class TenantCacheAndMysqlIT {

    @Autowired
    private TenantManagementService service;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Test
    void verifiesKeyViaRedisCacheAndEvictsImmediatelyOnDisable() {
        String tenantName = "it-tenant-" + UUID.randomUUID().toString().substring(0, 8);
        TenantEntity tenant = service.createTenant(tenantName, 1_500_000L);
        TenantManagementService.CreatedApiKeyView created = service.createApiKey(tenant.getId(), "IT Key", 45);
        String cacheKey = QuotaFlowConstants.REDIS_API_KEY_CACHE + ApiKeyHashUtil.sha256Hex(created.rawApiKey());

        ApiKeyVerifyResult first = service.verifyApiKey(created.rawApiKey());
        assertTrue(first.valid());
        assertEquals(tenant.getId(), first.tenantId());
        assertNotNull(redisTemplate.opsForValue().get(cacheKey), "Key verification must populate Redis cache");

        // Disable key -> must update MySQL and delete Redis cache immediately
        service.disableApiKey(created.keyId());
        assertNull(redisTemplate.opsForValue().get(cacheKey), "Disabling key must evict Redis cache");

        ApiKeyVerifyResult afterDisable = service.verifyApiKey(created.rawApiKey());
        assertFalse(afterDisable.valid());
        assertEquals("DISABLED", afterDisable.status());
    }

    @Test
    void cachesShortTtlNullSentinelForUnknownApiKey() {
        String missingKey = "qf_live_missing_" + UUID.randomUUID();
        String cacheKey = QuotaFlowConstants.REDIS_API_KEY_CACHE + ApiKeyHashUtil.sha256Hex(missingKey);

        ApiKeyVerifyResult result = service.verifyApiKey(missingKey);
        assertFalse(result.valid());
        assertEquals(QuotaFlowConstants.REDIS_NULL_SENTINEL, redisTemplate.opsForValue().get(cacheKey));
        Long ttl = redisTemplate.getExpire(cacheKey);
        assertTrue(ttl != null && ttl > 0 && ttl <= 60, "Null sentinel TTL should be <= 60s");
    }
}
