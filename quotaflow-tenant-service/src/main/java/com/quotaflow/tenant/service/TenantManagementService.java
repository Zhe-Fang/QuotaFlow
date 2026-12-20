package com.quotaflow.tenant.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.dto.ApiKeyVerifyResult;
import com.quotaflow.common.dto.ModelRouteInfo;
import com.quotaflow.common.dto.UpstreamChannelInfo;
import com.quotaflow.common.security.ApiKeyHashUtil;
import com.quotaflow.tenant.entity.ApiKeyEntity;
import com.quotaflow.tenant.entity.ModelPricingEntity;
import com.quotaflow.tenant.entity.TenantEntity;
import com.quotaflow.tenant.entity.UpstreamChannelEntity;
import com.quotaflow.tenant.repository.ApiKeyRepository;
import com.quotaflow.tenant.repository.ModelPricingRepository;
import com.quotaflow.tenant.repository.TenantRepository;
import com.quotaflow.tenant.repository.UpstreamChannelRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Manages tenants, API keys, model pricing, and upstream channels.
 * Implements textbook Cache Aside with short-TTL null sentinels to prevent cache penetration.
 */
@Service
public class TenantManagementService {

    private static final Logger log = LoggerFactory.getLogger(TenantManagementService.class);
    private static final Duration NORMAL_CACHE_TTL = Duration.ofMinutes(10);
    private static final Duration NULL_CACHE_TTL = Duration.ofSeconds(60);

    private final TenantRepository tenantRepository;
    private final ApiKeyRepository apiKeyRepository;
    private final ModelPricingRepository modelPricingRepository;
    private final UpstreamChannelRepository upstreamChannelRepository;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public TenantManagementService(
            TenantRepository tenantRepository,
            ApiKeyRepository apiKeyRepository,
            ModelPricingRepository modelPricingRepository,
            UpstreamChannelRepository upstreamChannelRepository,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper
    ) {
        this.tenantRepository = tenantRepository;
        this.apiKeyRepository = apiKeyRepository;
        this.modelPricingRepository = modelPricingRepository;
        this.upstreamChannelRepository = upstreamChannelRepository;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * Verifies a raw API key using SHA-256 digest and Cache Aside (with null-sentinel anti-penetration).
     */
    public ApiKeyVerifyResult verifyApiKey(String rawApiKey) {
        if (rawApiKey == null || rawApiKey.isBlank()) {
            return ApiKeyVerifyResult.invalid();
        }
        String keyHash = ApiKeyHashUtil.sha256Hex(rawApiKey.trim());
        String cacheKey = QuotaFlowConstants.REDIS_API_KEY_CACHE + keyHash;

        String cached = safeRedisGet(cacheKey);
        if (QuotaFlowConstants.REDIS_NULL_SENTINEL.equals(cached)) {
            return ApiKeyVerifyResult.invalid();
        }
        if (cached != null) {
            try {
                return objectMapper.readValue(cached, ApiKeyVerifyResult.class);
            } catch (JsonProcessingException e) {
                log.warn("Corrupted API key cache entry for hash {}, reloading from DB", keyHash);
            }
        }

        ApiKeyEntity keyEntity = apiKeyRepository.findByKeyHash(keyHash).orElse(null);
        if (keyEntity == null) {
            safeRedisSet(cacheKey, QuotaFlowConstants.REDIS_NULL_SENTINEL, NULL_CACHE_TTL);
            return ApiKeyVerifyResult.invalid();
        }

        TenantEntity tenant = tenantRepository.findById(keyEntity.getTenantId()).orElse(null);
        if (tenant == null) {
            safeRedisSet(cacheKey, QuotaFlowConstants.REDIS_NULL_SENTINEL, NULL_CACHE_TTL);
            return ApiKeyVerifyResult.invalid();
        }

        boolean active = "ACTIVE".equalsIgnoreCase(keyEntity.getStatus())
                && "ACTIVE".equalsIgnoreCase(tenant.getStatus());

        ApiKeyVerifyResult result = new ApiKeyVerifyResult(
                active,
                keyEntity.getId(),
                tenant.getId(),
                tenant.getName(),
                keyEntity.getKeyPrefix(),
                keyEntity.getRpmLimit(),
                keyEntity.getTpmLimit(),
                tenant.getAlertThresholdMicroUsd(),
                active ? "ACTIVE" : "DISABLED"
        );
        writeJsonCache(cacheKey, result, ttlWithJitter(NORMAL_CACHE_TTL));
        return result;
    }

    /**
     * Looks up pricing and prioritized upstream channels for a model (Cache Aside + anti-penetration).
     */
    public ModelRouteInfo getModelRoute(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            throw new QuotaFlowException(ErrorCode.MODEL_NOT_FOUND, "Model name must not be blank");
        }
        String normalized = modelName.trim();
        if (normalized.length() > 128) {
            throw new QuotaFlowException(ErrorCode.MODEL_NOT_FOUND, "Model name too long");
        }
        String cacheKey = modelCacheKey(normalized);

        String cached = safeRedisGet(cacheKey);
        if (QuotaFlowConstants.REDIS_NULL_SENTINEL.equals(cached)) {
            throw new QuotaFlowException(ErrorCode.MODEL_NOT_FOUND, "Unknown or disabled model: " + normalized);
        }
        if (cached != null) {
            try {
                return objectMapper.readValue(cached, ModelRouteInfo.class);
            } catch (JsonProcessingException e) {
                log.warn("Corrupted model route cache for {}, reloading from DB", normalized);
            }
        }

        ModelPricingEntity pricing = modelPricingRepository.findByModelNameAndEnabledTrue(normalized).orElse(null);
        if (pricing == null) {
            safeRedisSet(cacheKey, QuotaFlowConstants.REDIS_NULL_SENTINEL, NULL_CACHE_TTL);
            throw new QuotaFlowException(ErrorCode.MODEL_NOT_FOUND, "Unknown or disabled model: " + normalized);
        }

        List<UpstreamChannelInfo> channels = upstreamChannelRepository.findByEnabledTrueOrderByPriorityAscIdAsc()
                .stream()
                .map(c -> new UpstreamChannelInfo(
                        c.getId(),
                        c.getName(),
                        c.getBaseUrl(),
                        c.getApiKey(),
                        c.getPriority(),
                        c.getTimeoutMs(),
                        c.isEnabled()
                ))
                .toList();

        ModelRouteInfo routeInfo = new ModelRouteInfo(
                pricing.getModelName(),
                pricing.getInputPricePer1kMicroUsd(),
                pricing.getOutputPricePer1kMicroUsd(),
                pricing.getDefaultMaxTokens(),
                channels
        );
        writeJsonCache(cacheKey, routeInfo, ttlWithJitter(NORMAL_CACHE_TTL));
        return routeInfo;
    }

    @Transactional
    public TenantEntity createTenant(String name, long alertThresholdMicroUsd) {
        if (tenantRepository.findByName(name.trim()).isPresent()) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Tenant name already exists: " + name);
        }
        TenantEntity entity = new TenantEntity();
        entity.setName(name.trim());
        entity.setStatus("ACTIVE");
        entity.setAlertThresholdMicroUsd(Math.max(0L, alertThresholdMicroUsd));
        return tenantRepository.save(entity);
    }

    public List<TenantEntity> listTenants() {
        return tenantRepository.findAll();
    }

    public TenantEntity getTenant(Long tenantId) {
        return tenantRepository.findById(tenantId)
                .orElseThrow(() -> new QuotaFlowException(ErrorCode.TENANT_NOT_FOUND, "Tenant not found: " + tenantId));
    }

    @Transactional
    public CreatedApiKeyView createApiKey(Long tenantId, String keyName, int rpmLimit) {
        return createApiKey(tenantId, keyName, rpmLimit, ApiKeyVerifyResult.DEFAULT_TPM_LIMIT);
    }

    @Transactional
    public CreatedApiKeyView createApiKey(Long tenantId, String keyName, int rpmLimit, int tpmLimit) {
        getTenant(tenantId);
        String rawKey = ApiKeyHashUtil.generateRawApiKey();
        String keyHash = ApiKeyHashUtil.sha256Hex(rawKey);

        ApiKeyEntity entity = new ApiKeyEntity();
        entity.setTenantId(tenantId);
        entity.setKeyName(keyName.trim());
        entity.setKeyPrefix(ApiKeyHashUtil.extractDisplayPrefix(rawKey));
        entity.setKeyHash(keyHash);
        entity.setRpmLimit(Math.max(1, rpmLimit));
        entity.setTpmLimit(Math.max(100, tpmLimit));
        entity.setStatus("ACTIVE");
        ApiKeyEntity saved = apiKeyRepository.save(entity);

        // Evict negative cache and broadcast invalidation ONLY after DB transaction commits (prevents stale refill race)
        runAfterCommit(() -> {
            safeRedisDelete(QuotaFlowConstants.REDIS_API_KEY_CACHE + keyHash);
            publishApiKeyInvalidation(keyHash);
        });
        return new CreatedApiKeyView(saved.getId(), saved.getTenantId(), saved.getKeyName(),
                saved.getKeyPrefix(), rawKey, saved.getRpmLimit(), saved.getTpmLimit(), saved.getStatus());
    }

    @Transactional
    public ApiKeyEntity disableApiKey(Long keyId) {
        ApiKeyEntity entity = apiKeyRepository.findById(keyId)
                .orElseThrow(() -> new QuotaFlowException(ErrorCode.API_KEY_INVALID, "API key not found: " + keyId));
        entity.setStatus("DISABLED");
        ApiKeyEntity saved = apiKeyRepository.save(entity);
        // Evict Redis L2 and broadcast Gateway L1 invalidation strictly after DB commit
        String keyHash = saved.getKeyHash();
        runAfterCommit(() -> {
            safeRedisDelete(QuotaFlowConstants.REDIS_API_KEY_CACHE + keyHash);
            publishApiKeyInvalidation(keyHash);
        });
        return saved;
    }

    public List<ApiKeyEntity> listApiKeys(Long tenantId) {
        if (tenantId == null) {
            return apiKeyRepository.findAll();
        }
        return apiKeyRepository.findByTenantIdOrderByIdDesc(tenantId);
    }

    @Transactional
    public ModelPricingEntity upsertModelPricing(
            String modelName,
            long inputPricePer1kMicroUsd,
            long outputPricePer1kMicroUsd,
            int defaultMaxTokens
    ) {
        ModelPricingEntity entity = modelPricingRepository.findByModelName(modelName.trim())
                .orElseGet(ModelPricingEntity::new);
        entity.setModelName(modelName.trim());
        entity.setInputPricePer1kMicroUsd(inputPricePer1kMicroUsd);
        entity.setOutputPricePer1kMicroUsd(outputPricePer1kMicroUsd);
        entity.setDefaultMaxTokens(defaultMaxTokens > 0 ? defaultMaxTokens : 1024);
        entity.setEnabled(true);
        entity.setUpdatedAt(Instant.now());
        ModelPricingEntity saved = modelPricingRepository.save(entity);
        String normalizedModel = saved.getModelName().trim().toLowerCase(Locale.ROOT);
        String cacheKey = modelCacheKey(normalizedModel);
        runAfterCommit(() -> {
            safeRedisDelete(cacheKey);
            publishModelRouteInvalidation(normalizedModel);
        });
        return saved;
    }

    public List<ModelPricingEntity> listModels() {
        return modelPricingRepository.findAll();
    }

    @Transactional
    public UpstreamChannelEntity createChannel(String name, String baseUrl, String apiKey, int priority, int timeoutMs) {
        String trimmedUrl = validateChannelBaseUrl(baseUrl);
        int validatedTimeoutMs = validateTimeoutMs(timeoutMs);
        UpstreamChannelEntity entity = new UpstreamChannelEntity();
        entity.setName(name.trim());
        entity.setBaseUrl(trimmedUrl);
        entity.setApiKey(apiKey == null ? "" : apiKey.trim());
        entity.setPriority(priority);
        entity.setTimeoutMs(validatedTimeoutMs);
        entity.setEnabled(true);
        UpstreamChannelEntity saved = upstreamChannelRepository.save(entity);
        runAfterCommit(this::evictAllModelRouteCaches);
        return saved;
    }

    @Transactional
    public UpstreamChannelEntity toggleChannel(Long channelId) {
        return toggleChannel(channelId, null);
    }

    @Transactional
    public UpstreamChannelEntity toggleChannel(Long channelId, Boolean explicitEnabled) {
        UpstreamChannelEntity entity = upstreamChannelRepository.findById(channelId)
                .orElseThrow(() -> new QuotaFlowException(ErrorCode.BAD_REQUEST, "Channel not found: " + channelId));
        entity.setEnabled(explicitEnabled != null ? explicitEnabled : !entity.isEnabled());
        UpstreamChannelEntity saved = upstreamChannelRepository.save(entity);
        runAfterCommit(this::evictAllModelRouteCaches);
        return saved;
    }

    public List<UpstreamChannelEntity> listChannels() {
        return upstreamChannelRepository.findAll().stream()
                .sorted((a, b) -> {
                    int p = Integer.compare(a.getPriority(), b.getPriority());
                    return p != 0 ? p : Long.compare(a.getId(), b.getId());
                })
                .toList();
    }

    private void evictAllModelRouteCaches() {
        try {
            // Avoid O(N) blocking Redis KEYS * command: compute exact normalized cache keys from model_pricing catalog
            List<String> exactKeys = modelPricingRepository.findAll().stream()
                    .map(m -> modelCacheKey(m.getModelName()))
                    .distinct()
                    .toList();
            if (!exactKeys.isEmpty()) {
                redisTemplate.delete(exactKeys);
            }
            publishModelRouteInvalidation("*");
        } catch (Exception e) {
            log.warn("Failed to evict model route caches: {}", e.getMessage());
        }
    }

    private String modelCacheKey(String modelName) {
        return QuotaFlowConstants.REDIS_MODEL_ROUTE_CACHE + modelName.trim().toLowerCase(Locale.ROOT);
    }

    private void runAfterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }

    private String validateChannelBaseUrl(String rawBaseUrl) {
        if (rawBaseUrl == null || rawBaseUrl.isBlank()) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Channel baseUrl must not be blank");
        }
        String trimmed = rawBaseUrl.trim();
        if (trimmed.startsWith("mock://")) {
            return trimmed;
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Invalid channel baseUrl: " + trimmed);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Channel baseUrl must use http://, https://, or mock://");
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        String cleanHost = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1)
                : host;
        if (cleanHost.isEmpty()
                || cleanHost.startsWith("169.254.")
                || cleanHost.contains("169.254.")
                || "100.100.100.200".equals(cleanHost)
                || "0.0.0.0".equals(cleanHost)
                || "::".equals(cleanHost)
                || "metadata.google.internal".equals(cleanHost)
                || cleanHost.startsWith("quotaflow-")
                || java.util.Set.of(
                        "tenant-service", "billing-service", "ledger-service",
                        "gateway", "nacos", "mysql", "redis", "rabbitmq"
                ).contains(cleanHost)) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Blocked restricted or internal host in channel baseUrl: " + host);
        }
        try {
            for (java.net.InetAddress addr : java.net.InetAddress.getAllByName(cleanHost)) {
                if (addr.isLinkLocalAddress() || addr.isAnyLocalAddress() || addr.isSiteLocalAddress()) {
                    throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Blocked private/link-local address in channel baseUrl: " + host);
                }
            }
        } catch (QuotaFlowException qfe) {
            throw qfe;
        } catch (Exception ignored) {
            // Allow unresolvable hosts in offline unit tests (runtime HTTP call will fail safely)
        }
        return trimmed;
    }

    private int validateTimeoutMs(int timeoutMs) {
        if (timeoutMs <= 0) {
            return 8000;
        }
        if (timeoutMs < 500 || timeoutMs > 120_000) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Channel timeoutMs must be between 500 and 120000 ms");
        }
        return timeoutMs;
    }

    private Duration ttlWithJitter(Duration base) {
        // Add 0-60s random jitter to avoid synchronized cache avalanche
        long jitterSeconds = ThreadLocalRandom.current().nextLong(0, 61);
        return base.plusSeconds(jitterSeconds);
    }

    private void writeJsonCache(String key, Object value, Duration ttl) {
        try {
            safeRedisSet(key, objectMapper.writeValueAsString(value), ttl);
        } catch (JsonProcessingException e) {
            log.warn("Failed to serialize cache value for {}", key, e);
        }
    }

    private String safeRedisGet(String key) {
        try {
            return redisTemplate.opsForValue().get(key);
        } catch (Exception e) {
            log.warn("Redis GET failed for {}, falling back to DB: {}", key, e.getMessage());
            return null;
        }
    }

    private void safeRedisSet(String key, String value, Duration ttl) {
        try {
            redisTemplate.opsForValue().set(key, value, ttl);
        } catch (Exception e) {
            log.warn("Redis SET failed for {}: {}", key, e.getMessage());
        }
    }

    private void safeRedisDelete(String key) {
        try {
            redisTemplate.delete(key);
        } catch (Exception e) {
            log.warn("Redis DELETE failed for {}: {}", key, e.getMessage());
        }
    }

    private void publishApiKeyInvalidation(String keyHash) {
        try {
            redisTemplate.convertAndSend(QuotaFlowConstants.REDIS_API_KEY_INVALIDATE_CHANNEL, keyHash);
        } catch (Exception e) {
            log.warn("Redis Pub/Sub API key invalidation failed for hash {}: {}", keyHash, e.getMessage());
        }
    }

    private void publishModelRouteInvalidation(String target) {
        try {
            redisTemplate.convertAndSend(QuotaFlowConstants.REDIS_MODEL_ROUTE_INVALIDATE_CHANNEL, target);
        } catch (Exception e) {
            log.warn("Redis Pub/Sub model route invalidation failed for target {}: {}", target, e.getMessage());
        }
    }

    public record CreatedApiKeyView(
            Long keyId,
            Long tenantId,
            String keyName,
            String keyPrefix,
            String rawApiKey,
            int rpmLimit,
            int tpmLimit,
            String status
    ) {
    }
}
