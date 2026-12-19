package com.quotaflow.billing.service;

import com.quotaflow.billing.entity.TenantWalletEntity;
import com.quotaflow.billing.entity.WalletTopupEntity;
import com.quotaflow.billing.repository.TenantWalletRepository;
import com.quotaflow.billing.repository.WalletTopupRepository;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.constant.QuotaFlowConstants;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Manages tenant wallet balances and top-ups.
 * Uses Redisson distributed locks strictly OUTSIDE TransactionTemplate so MySQL commits
 * before releasing the distributed lock (preventing lock-before-commit race conditions).
 */
@Service
public class WalletService {

    private final TenantWalletRepository walletRepository;
    private final WalletTopupRepository topupRepository;
    private final RedisQuotaEngine quotaEngine;
    private final RedissonClient redissonClient;
    private final TransactionTemplate transactionTemplate;

    public WalletService(
            TenantWalletRepository walletRepository,
            WalletTopupRepository topupRepository,
            RedisQuotaEngine quotaEngine,
            RedissonClient redissonClient,
            TransactionTemplate transactionTemplate
    ) {
        this.walletRepository = walletRepository;
        this.topupRepository = topupRepository;
        this.quotaEngine = quotaEngine;
        this.redissonClient = redissonClient;
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * Hydrates qf:balance:{tenantId} from MySQL under a Redisson distributed lock if Redis is cold.
     */
    public long ensureBalanceHydrated(Long tenantId) {
        Long existing = quotaEngine.getBalanceOrNull(tenantId);
        if (existing != null) {
            return existing;
        }
        return executeWithTenantLock(tenantId, () -> {
            Long doubleChecked = quotaEngine.getBalanceOrNull(tenantId);
            if (doubleChecked != null) {
                return doubleChecked;
            }
            TenantWalletEntity wallet = transactionTemplate.execute(status ->
                    walletRepository.findById(tenantId).orElseGet(() -> createEmptyWallet(tenantId))
            );
            long bal = wallet == null ? 0L : wallet.getBalanceMicroUsd();
            quotaEngine.setBalanceIfAbsent(tenantId, bal);
            return bal;
        });
    }

    /**
     * Idempotent tenant balance top-up guarded by a Redisson distributed lock.
     * Commits MySQL transaction BEFORE updating Redis and releasing the lock.
     */
    public WalletSnapshot topUp(Long tenantId, long amountMicroUsd, String topupRef, String remark) {
        if (amountMicroUsd <= 0) {
            throw new QuotaFlowException(ErrorCode.BAD_REQUEST, "Top-up amount must be positive");
        }
        String resolvedRef = (topupRef == null || topupRef.isBlank())
                ? "topup-" + UUID.randomUUID()
                : topupRef.trim();

        return executeWithTenantLock(tenantId, () -> {
            TopUpTxResult txResult = transactionTemplate.execute(status -> {
                if (topupRepository.findByTopupRef(resolvedRef).isPresent()) {
                    TenantWalletEntity existingWallet = walletRepository.findById(tenantId)
                            .orElseGet(() -> createEmptyWallet(tenantId));
                    return new TopUpTxResult(false, existingWallet.getBalanceMicroUsd(), existingWallet.getTotalTopupMicroUsd());
                }

                TenantWalletEntity wallet = walletRepository.findById(tenantId)
                        .orElseGet(() -> createEmptyWallet(tenantId));

                long baseline = wallet.getBalanceMicroUsd();
                Long redisCurrent = quotaEngine.getBalanceOrNull(tenantId);
                long effectiveBase = redisCurrent != null ? redisCurrent : baseline;

                wallet.setBalanceMicroUsd(effectiveBase + amountMicroUsd);
                wallet.setTotalTopupMicroUsd(wallet.getTotalTopupMicroUsd() + amountMicroUsd);
                wallet.setUpdatedAt(Instant.now());
                walletRepository.save(wallet);

                WalletTopupEntity topup = new WalletTopupEntity();
                topup.setTenantId(tenantId);
                topup.setTopupRef(resolvedRef);
                topup.setAmountMicroUsd(amountMicroUsd);
                topup.setRemark(remark == null ? "" : remark.trim());
                topupRepository.save(topup);

                return new TopUpTxResult(true, baseline, wallet.getTotalTopupMicroUsd());
            });

            if (txResult == null || !txResult.applied()) {
                return getWalletSnapshot(tenantId);
            }

            // MySQL transaction is now committed; safely hydrate/increment Redis while still holding the lock
            if (quotaEngine.getBalanceOrNull(tenantId) == null) {
                quotaEngine.setBalanceIfAbsent(tenantId, txResult.previousMysqlBalance());
            }
            Long newRedisBalance = quotaEngine.incrementBalance(tenantId, amountMicroUsd);
            long resolvedBalance = newRedisBalance == null
                    ? txResult.previousMysqlBalance() + amountMicroUsd
                    : newRedisBalance;

            return new WalletSnapshot(tenantId, resolvedBalance, resolvedBalance, txResult.totalTopupMicroUsd(), true);
        });
    }

    /**
     * Synchronizes hot Redis balance back into MySQL tenant_wallets under Redisson lock.
     */
    public WalletSnapshot syncBalanceToMysql(Long tenantId) {
        return executeWithTenantLock(tenantId, () -> transactionTemplate.execute(status -> {
            TenantWalletEntity wallet = walletRepository.findById(tenantId)
                    .orElseGet(() -> createEmptyWallet(tenantId));
            Long redisBalance = quotaEngine.getBalanceOrNull(tenantId);
            if (redisBalance == null) {
                quotaEngine.setBalanceIfAbsent(tenantId, wallet.getBalanceMicroUsd());
                redisBalance = wallet.getBalanceMicroUsd();
            }
            boolean alreadyAligned = redisBalance == wallet.getBalanceMicroUsd();
            wallet.setBalanceMicroUsd(redisBalance);
            wallet.setUpdatedAt(Instant.now());
            walletRepository.save(wallet);
            return new WalletSnapshot(tenantId, redisBalance, wallet.getBalanceMicroUsd(),
                    wallet.getTotalTopupMicroUsd(), alreadyAligned);
        }));
    }

    /**
     * Flushes all wallets whose hot Redis balance has drifted from their MySQL checkpoint.
     * Skips already-aligned wallets to avoid unnecessary lock contention and disk writes.
     */
    public int syncAllDriftedWallets() {
        int synced = 0;
        for (TenantWalletEntity w : walletRepository.findAll()) {
            Long redisVal = quotaEngine.getBalanceOrNull(w.getTenantId());
            if (redisVal != null && redisVal != w.getBalanceMicroUsd()) {
                syncBalanceToMysql(w.getTenantId());
                synced++;
            }
        }
        return synced;
    }

    /**
     * Deterministic bookkeeping reconciliation:
     *   expectedBalance = totalTopupMicroUsd - ledgerTotalCostMicroUsd.
     * Detects any Redis-vs-ledger drift (e.g., after an ungraceful Redis restart/AOF loss),
     * and when autoRepair=true, repairs MySQL inside TransactionTemplate before restoring Redis
     * while holding the per-tenant Redisson lock.
     */
    public ReconciliationReport reconcileBalance(
            Long tenantId,
            long ledgerTotalRequests,
            long ledgerTotalCostMicroUsd,
            boolean autoRepair
    ) {
        return executeWithTenantLock(tenantId, () -> {
            TenantWalletEntity wallet = transactionTemplate.execute(status ->
                    walletRepository.findById(tenantId).orElseGet(() -> createEmptyWallet(tenantId))
            );
            long totalTopup = wallet == null ? 0L : wallet.getTotalTopupMicroUsd();
            long mysqlBefore = wallet == null ? 0L : wallet.getBalanceMicroUsd();
            Long redisCurrent = quotaEngine.getBalanceOrNull(tenantId);
            long redisBefore = redisCurrent == null ? mysqlBefore : redisCurrent;

            long expectedBalance = totalTopup - ledgerTotalCostMicroUsd;
            long drift = redisBefore - expectedBalance;
            boolean balanced = (drift == 0L);
            boolean repaired = false;
            long redisAfter = redisBefore;
            long mysqlAfter = mysqlBefore;

            if (autoRepair && (!balanced || mysqlBefore != expectedBalance || redisCurrent == null)) {
                transactionTemplate.executeWithoutResult(status -> {
                    TenantWalletEntity managed = walletRepository.findById(tenantId)
                            .orElseGet(() -> createEmptyWallet(tenantId));
                    managed.setBalanceMicroUsd(expectedBalance);
                    managed.setUpdatedAt(Instant.now());
                    walletRepository.save(managed);
                });
                // MySQL is committed; now atomically align Redis while still holding the Redisson lock
                quotaEngine.setBalance(tenantId, expectedBalance);
                mysqlAfter = expectedBalance;
                redisAfter = expectedBalance;
                repaired = true;
                balanced = true;
                drift = 0L;
            }

            return new ReconciliationReport(
                    tenantId,
                    totalTopup,
                    ledgerTotalRequests,
                    ledgerTotalCostMicroUsd,
                    expectedBalance,
                    redisAfter,
                    mysqlAfter,
                    drift,
                    balanced,
                    repaired,
                    Instant.now()
            );
        });
    }

    public List<WalletSnapshot> listAllWallets() {
        return walletRepository.findAll().stream()
                .map(w -> {
                    Long redisVal = quotaEngine.getBalanceOrNull(w.getTenantId());
                    long live = redisVal == null ? w.getBalanceMicroUsd() : redisVal;
                    return new WalletSnapshot(w.getTenantId(), live, w.getBalanceMicroUsd(),
                            w.getTotalTopupMicroUsd(), redisVal == null || redisVal == w.getBalanceMicroUsd());
                })
                .toList();
    }

    public WalletSnapshot getWalletSnapshot(Long tenantId) {
        TenantWalletEntity w = walletRepository.findById(tenantId)
                .orElseGet(() -> createEmptyWallet(tenantId));
        Long redisVal = quotaEngine.getBalanceOrNull(tenantId);
        long live = redisVal == null ? w.getBalanceMicroUsd() : redisVal;
        return new WalletSnapshot(tenantId, live, w.getBalanceMicroUsd(),
                w.getTotalTopupMicroUsd(), redisVal == null || redisVal == w.getBalanceMicroUsd());
    }

    public List<WalletTopupEntity> listRecentTopups(Long tenantId) {
        return topupRepository.findTop20ByTenantIdOrderByIdDesc(tenantId);
    }

    private TenantWalletEntity createEmptyWallet(Long tenantId) {
        TenantWalletEntity wallet = new TenantWalletEntity();
        wallet.setTenantId(tenantId);
        wallet.setBalanceMicroUsd(0L);
        wallet.setTotalTopupMicroUsd(0L);
        wallet.setUpdatedAt(Instant.now());
        return walletRepository.save(wallet);
    }

    private <T> T executeWithTenantLock(Long tenantId, java.util.function.Supplier<T> action) {
        RLock lock = redissonClient.getLock(QuotaFlowConstants.REDIS_LOCK_BALANCE_PREFIX + tenantId);
        boolean locked = false;
        try {
            locked = lock.tryLock(5, 15, TimeUnit.SECONDS);
            if (!locked) {
                throw new QuotaFlowException(ErrorCode.INTERNAL_ERROR, "Failed to acquire wallet lock for tenant " + tenantId);
            }
            return action.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new QuotaFlowException(ErrorCode.INTERNAL_ERROR, "Interrupted while waiting for wallet lock");
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private record TopUpTxResult(boolean applied, long previousMysqlBalance, long totalTopupMicroUsd) {}

    public record WalletSnapshot(
            Long tenantId,
            long redisBalanceMicroUsd,
            long mysqlBalanceMicroUsd,
            long totalTopupMicroUsd,
            boolean aligned
    ) {}

    public record ReconciliationReport(
            Long tenantId,
            long totalTopupMicroUsd,
            long ledgerTotalRequests,
            long ledgerTotalCostMicroUsd,
            long expectedBalanceMicroUsd,
            long redisBalanceMicroUsd,
            long mysqlBalanceMicroUsd,
            long driftMicroUsd,
            boolean balanced,
            boolean repaired,
            Instant checkedAt
    ) {}
}
