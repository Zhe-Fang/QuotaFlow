package com.quotaflow.billing.service;

import com.quotaflow.common.constant.QuotaFlowConstants;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Executes atomic Redis Lua scripts for quota reserve, settle, rollback, and request idempotency.
 */
@Component
public class RedisQuotaEngine {

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<List> reserveScript;
    private final DefaultRedisScript<List> settleScript;
    private final DefaultRedisScript<List> rollbackScript;
    private final DefaultRedisScript<List> tpmBucketScript;
    private final DefaultRedisScript<List> activeSummaryScript;
    private final long reserveRedisTtlSeconds;

    public RedisQuotaEngine(
            StringRedisTemplate redisTemplate,
            @Value("${quotaflow.reserve.redis-ttl-seconds:3600}") long reserveRedisTtlSeconds
    ) {
        this.redisTemplate = redisTemplate;
        this.reserveRedisTtlSeconds = reserveRedisTtlSeconds;
        this.reserveScript = loadScript("lua/quota_reserve.lua");
        this.settleScript = loadScript("lua/quota_settle.lua");
        this.rollbackScript = loadScript("lua/quota_rollback.lua");
        this.tpmBucketScript = loadScript("lua/tpm_token_bucket.lua");
        this.activeSummaryScript = loadScript("lua/active_reservations_summary.lua");
    }

    private DefaultRedisScript<List> loadScript(String classpathLocation) {
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(classpathLocation));
        script.setResultType(List.class);
        return script;
    }

    /**
     * Marks an idempotency key for 10 minutes using Redis SET NX EX.
     * Returns true if this is a brand-new request, false if duplicate.
     */
    public boolean tryAcquireIdempotencyKey(Long tenantId, String idempotencyKey, String requestId) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return true;
        }
        String key = QuotaFlowConstants.REDIS_IDEMPOTENCY_PREFIX + tenantId + ":" + idempotencyKey.trim();
        Boolean acquired = redisTemplate.opsForValue().setIfAbsent(key, requestId, Duration.ofMinutes(10));
        return Boolean.TRUE.equals(acquired);
    }

    /**
     * Releases an idempotency key when a request fails before settlement (e.g. 402/404/502 rollback)
     * so the client can legitimately retry after topping up or transient failure recovery.
     */
    public void releaseIdempotencyKey(Long tenantId, String idempotencyKey) {
        if (tenantId == null || idempotencyKey == null || idempotencyKey.isBlank()) {
            return;
        }
        try {
            redisTemplate.delete(QuotaFlowConstants.REDIS_IDEMPOTENCY_PREFIX + tenantId + ":" + idempotencyKey.trim());
        } catch (Exception ignored) {
            // Best-effort cleanup
        }
    }

    public ReserveResult reserve(Long tenantId, String requestId, long reserveMicroUsd) {
        List<?> raw = redisTemplate.execute(
                reserveScript,
                List.of(balanceKey(tenantId), reserveKey(requestId), activeReserveKey(tenantId)),
                String.valueOf(reserveMicroUsd),
                String.valueOf(reserveRedisTtlSeconds),
                String.valueOf(tenantId),
                requestId
        );
        int code = toInt(raw, 0, -2);
        long balance = toLong(raw, 1, 0L);
        return new ReserveResult(code, balance);
    }

    public SettleResult settle(Long tenantId, String requestId, long actualCostMicroUsd) {
        List<?> raw = redisTemplate.execute(
                settleScript,
                List.of(balanceKey(tenantId), reserveKey(requestId), activeReserveKey(tenantId)),
                String.valueOf(actualCostMicroUsd),
                requestId
        );
        int code = toInt(raw, 0, -1);
        long balance = toLong(raw, 1, 0L);
        return new SettleResult(code == 1 || code == 2, balance, code);
    }

    public RollbackResult rollback(Long tenantId, String requestId) {
        List<?> raw = redisTemplate.execute(
                rollbackScript,
                List.of(balanceKey(tenantId), reserveKey(requestId), activeReserveKey(tenantId)),
                requestId
        );
        int code = toInt(raw, 0, 0);
        long balance = toLong(raw, 1, 0L);
        return new RollbackResult(code == 1, balance, code);
    }

    /**
     * Atomically summarizes genuinely active (status=RESERVED) reservations for a tenant
     * and prunes stale set entries in a single Redis Lua RTT.
     * Fails closed by propagating Redis errors so hydration/reconciliation never assumes zero holds.
     */
    public ActiveReservationSummary summarizeActiveReservations(Long tenantId) {
        if (tenantId == null) {
            return new ActiveReservationSummary(0L, 0L);
        }
        List<?> raw = redisTemplate.execute(
                activeSummaryScript,
                List.of(activeReserveKey(tenantId)),
                QuotaFlowConstants.REDIS_RESERVE_PREFIX
        );
        return new ActiveReservationSummary(toLong(raw, 0, 0L), toLong(raw, 1, 0L));
    }

    /**
     * Sums reserved microUSD across all genuinely active (status=RESERVED) reservations for a tenant.
     */
    public long sumActiveReservedMicroUsd(Long tenantId) {
        return summarizeActiveReservations(tenantId).totalReservedMicroUsd();
    }

    /**
     * Counts genuinely active (status=RESERVED) in-flight reservations for a tenant while pruning stale set entries.
     */
    public long countActiveReservations(Long tenantId) {
        return summarizeActiveReservations(tenantId).activeCount();
    }

    /**
     * Stage-2 TPM deduction after LLM settlement: deducts additional tokens beyond Gateway stage-1 estimate
     * (covering actual completion_tokens + any prompt underestimation). Never throws to block billing.
     */
    public void deductActualCompletionTokens(Long apiKeyId, int tpmLimit, int additionalTokens) {
        if (apiKeyId == null || tpmLimit <= 0 || additionalTokens <= 0) {
            return;
        }
        try {
            redisTemplate.execute(
                    tpmBucketScript,
                    List.of(QuotaFlowConstants.REDIS_TPM_LIMIT_PREFIX + apiKeyId),
                    String.valueOf(System.currentTimeMillis()),
                    String.valueOf(tpmLimit),
                    String.valueOf(additionalTokens),
                    "POST_DEDUCT"
            );
        } catch (Exception ignored) {
            // Best-effort post-settlement TPM accounting
        }
    }

    public void setBalanceIfAbsent(Long tenantId, long balanceMicroUsd) {
        redisTemplate.opsForValue().setIfAbsent(balanceKey(tenantId), String.valueOf(balanceMicroUsd));
    }

    /**
     * Overwrites the Redis balance key. Call ONLY while holding the per-tenant Redisson lock
     * during explicit ledger-to-wallet drift repair.
     */
    public void setBalance(Long tenantId, long balanceMicroUsd) {
        redisTemplate.opsForValue().set(balanceKey(tenantId), String.valueOf(balanceMicroUsd));
    }

    public Long incrementBalance(Long tenantId, long deltaMicroUsd) {
        return redisTemplate.opsForValue().increment(balanceKey(tenantId), deltaMicroUsd);
    }

    public Long getBalanceOrNull(Long tenantId) {
        String val = redisTemplate.opsForValue().get(balanceKey(tenantId));
        return val == null ? null : Long.parseLong(val);
    }

    public List<Long> getBalancesBatch(List<Long> tenantIds) {
        if (tenantIds == null || tenantIds.isEmpty()) {
            return List.of();
        }
        List<String> keys = tenantIds.stream().map(RedisQuotaEngine::balanceKey).toList();
        List<String> values = redisTemplate.opsForValue().multiGet(keys);
        java.util.ArrayList<Long> result = new java.util.ArrayList<>(tenantIds.size());
        for (int i = 0; i < tenantIds.size(); i++) {
            String v = (values != null && i < values.size()) ? values.get(i) : null;
            result.add(v == null ? null : Long.parseLong(v));
        }
        return result;
    }

    public record ActiveReservationSummary(long activeCount, long totalReservedMicroUsd) {}

    public static String balanceKey(Long tenantId) {
        return QuotaFlowConstants.REDIS_BALANCE_PREFIX + tenantId;
    }

    public static String reserveKey(String requestId) {
        return QuotaFlowConstants.REDIS_RESERVE_PREFIX + requestId;
    }

    public static String activeReserveKey(Long tenantId) {
        return QuotaFlowConstants.REDIS_TENANT_RESERVE_ACTIVE_PREFIX + tenantId;
    }

    private int toInt(List<?> raw, int idx, int fallback) {
        if (raw == null || raw.size() <= idx || raw.get(idx) == null) {
            return fallback;
        }
        return ((Number) raw.get(idx)).intValue();
    }

    private long toLong(List<?> raw, int idx, long fallback) {
        if (raw == null || raw.size() <= idx || raw.get(idx) == null) {
            return fallback;
        }
        return ((Number) raw.get(idx)).longValue();
    }

    public record ReserveResult(int code, long balanceMicroUsd) {
        public boolean isSuccess() { return code == 1; }
        public boolean isInsufficientQuota() { return code == -1; }
        public boolean isBalanceMissing() { return code == -2; }
        public boolean isDuplicate() { return code == -3; }
    }

    public record SettleResult(boolean settled, long balanceAfterMicroUsd, int code) {
        public SettleResult(boolean settled, long balanceAfterMicroUsd) {
            this(settled, balanceAfterMicroUsd, settled ? 1 : -1);
        }
        public boolean isBalanceMissing() { return code == -2; }
        public boolean isLateCompensated() { return code == 2; }
    }

    public record RollbackResult(boolean rolledBack, long balanceAfterMicroUsd, int code) {
        public RollbackResult(boolean rolledBack, long balanceAfterMicroUsd) {
            this(rolledBack, balanceAfterMicroUsd, rolledBack ? 1 : 0);
        }
        public boolean isBalanceMissing() { return code == -2; }
    }
}
