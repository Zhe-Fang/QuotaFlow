package com.quotaflow.billing;

import com.quotaflow.billing.entity.BillingOutboxEntity;
import com.quotaflow.billing.repository.BillingOutboxRepository;
import com.quotaflow.billing.repository.WalletTopupRepository;
import com.quotaflow.billing.service.BillingOutboxRelayService;
import com.quotaflow.billing.service.ChannelHealthTracker;
import com.quotaflow.billing.service.RedisQuotaEngine;
import com.quotaflow.billing.service.WalletService;
import com.quotaflow.common.event.UsageSettledEvent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real MySQL + Real Redis Lua + Real Redisson + Real RabbitMQ integration tests for billing-service.
 */
@SpringBootTest(properties = "spring.cloud.nacos.discovery.enabled=false")
class BillingRedisLuaAndOutboxIT {

    @Autowired
    private RedisQuotaEngine quotaEngine;

    @Autowired
    private WalletService walletService;

    @Autowired
    private ChannelHealthTracker healthTracker;

    @Autowired
    private BillingOutboxRelayService outboxRelayService;

    @Autowired
    private BillingOutboxRepository outboxRepository;

    @Autowired
    private WalletTopupRepository topupRepository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Test
    void fiftyConcurrentThreadsNeverOverdrawRedisLuaBalance() throws Exception {
        long testTenantId = 900_000L + (System.nanoTime() % 90_000L);
        String balKey = RedisQuotaEngine.balanceKey(testTenantId);
        redisTemplate.opsForValue().set(balKey, "10000"); // exactly 10 reservations of 1000 each

        int threads = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger insufficient = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            final String reqId = "it-conc-" + testTenantId + "-" + i;
            pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    RedisQuotaEngine.ReserveResult res = quotaEngine.reserve(testTenantId, reqId, 1000L);
                    if (res.isSuccess()) {
                        succeeded.incrementAndGet();
                    } else if (res.isInsufficientQuota()) {
                        insufficient.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        assertTrue(ready.await(10, TimeUnit.SECONDS));
        start.countDown();
        assertTrue(done.await(20, TimeUnit.SECONDS));
        pool.shutdown();

        assertEquals(10, succeeded.get(), "Exactly 10 threads must succeed");
        assertEquals(40, insufficient.get(), "Exactly 40 threads must receive insufficient quota");
        assertEquals(0L, quotaEngine.getBalanceOrNull(testTenantId), "Final balance must be exactly 0 (zero overdraw)");
    }

    @Test
    void reserveSettleAndIdempotentRollbackWorkAtomicallyInRealRedis() {
        long testTenantId = 910_000L + (System.nanoTime() % 90_000L);
        redisTemplate.opsForValue().set(RedisQuotaEngine.balanceKey(testTenantId), "5000");

        String reqSettle = "it-settle-" + UUID.randomUUID();
        RedisQuotaEngine.ReserveResult r1 = quotaEngine.reserve(testTenantId, reqSettle, 1000L);
        assertTrue(r1.isSuccess());
        assertEquals(4000L, r1.balanceMicroUsd());

        // Settle actual cost = 350 -> refunds 650 -> balance becomes 4650
        RedisQuotaEngine.SettleResult s1 = quotaEngine.settle(testTenantId, reqSettle, 350L);
        assertTrue(s1.settled());
        assertEquals(4650L, s1.balanceAfterMicroUsd());

        // Subsequent rollback on already-settled request must be a safe no-op
        RedisQuotaEngine.RollbackResult rbNoop = quotaEngine.rollback(testTenantId, reqSettle);
        assertFalse(rbNoop.rolledBack());
        assertEquals(4650L, quotaEngine.getBalanceOrNull(testTenantId));

        // Fresh reserve followed by immediate rollback restores exact 4650
        String reqRb = "it-rb-" + UUID.randomUUID();
        assertTrue(quotaEngine.reserve(testTenantId, reqRb, 1200L).isSuccess());
        assertEquals(3450L, quotaEngine.getBalanceOrNull(testTenantId));
        RedisQuotaEngine.RollbackResult rb = quotaEngine.rollback(testTenantId, reqRb);
        assertTrue(rb.rolledBack());
        assertEquals(4650L, rb.balanceAfterMicroUsd());
    }

    @Test
    void redissonLockPreventsDuplicateConcurrentTopUp() throws Exception {
        long testTenantId = 920_000L + (System.nanoTime() % 90_000L);
        String ref = "it-topup-ref-" + UUID.randomUUID();
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    walletService.topUp(testTenantId, 500_000L, ref, "concurrent idempotency test");
                } catch (Exception ignored) {
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(20, TimeUnit.SECONDS));
        pool.shutdown();

        WalletService.WalletSnapshot snap = walletService.getWalletSnapshot(testTenantId);
        assertEquals(500_000L, snap.redisBalanceMicroUsd());
        assertEquals(500_000L, snap.totalTopupMicroUsd());
        assertTrue(topupRepository.findByTopupRef(ref).isPresent());
    }

    @Test
    void channelHealthTrackerTripsAndResetsCooldownInRealRedis() {
        long channelId = 880_000L + (System.nanoTime() % 10_000L);
        assertFalse(healthTracker.isInCooldown(channelId));
        healthTracker.recordFailure(channelId, "it-ch");
        healthTracker.recordFailure(channelId, "it-ch");
        assertFalse(healthTracker.isInCooldown(channelId));
        healthTracker.recordFailure(channelId, "it-ch");
        assertTrue(healthTracker.isInCooldown(channelId), "3rd failure must trip cooldown");

        healthTracker.recordSuccess(channelId);
        assertFalse(healthTracker.isInCooldown(channelId), "Success must clear cooldown");
    }

    @Test
    void outboxPersistsAndPublishesUsageSettledEventToRealRabbitMq() {
        long testTenantId = 930_000L + (System.nanoTime() % 10_000L);
        String reqId = "it-outbox-" + UUID.randomUUID();
        UsageSettledEvent event = new UsageSettledEvent(
                reqId, testTenantId, 1L, "gpt-4o-mini", "mock-primary",
                20, 30, 50, 200L, 21L, 9_999_979L, 2_000_000L, 12L, "SUCCEEDED", Instant.now()
        );
        outboxRelayService.enqueueAndPublish(event);

        BillingOutboxEntity row = outboxRepository.findAll().stream()
                .filter(r -> reqId.equals(r.getRequestId()))
                .findFirst()
                .orElseThrow();
        assertEquals("SENT", row.getStatus());
    }

    @Test
    void reconcileDetectsRedisDriftAndAutoRepairsUnderRedissonLock() {
        long testTenantId = 940_000L + (System.nanoTime() % 50_000L);
        String topupRef = "it-reconcile-" + UUID.randomUUID();
        walletService.topUp(testTenantId, 1_000_000L, topupRef, "reconciliation seed");

        // Simulate Redis AOF loss / drift: ledger recorded 150,000 cost (expected 850,000),
        // while Redis holds a drifted value of 920,000 (+70,000 drift).
        redisTemplate.opsForValue().set(RedisQuotaEngine.balanceKey(testTenantId), "920000");

        WalletService.ReconciliationReport audit = walletService.reconcileBalance(testTenantId, 12L, 150_000L, false);
        assertFalse(audit.balanced());
        assertFalse(audit.repaired());
        assertEquals(850_000L, audit.expectedBalanceMicroUsd());
        assertEquals(70_000L, audit.driftMicroUsd());

        WalletService.ReconciliationReport repaired = walletService.reconcileBalance(testTenantId, 12L, 150_000L, true);
        assertTrue(repaired.balanced());
        assertTrue(repaired.repaired());
        assertEquals(0L, repaired.driftMicroUsd());
        assertEquals(850_000L, repaired.redisBalanceMicroUsd());
        assertEquals(850_000L, repaired.mysqlBalanceMicroUsd());
        assertEquals(850_000L, quotaEngine.getBalanceOrNull(testTenantId));

        // Verify scheduled-style checkpoint sync flushes a drifted Redis deduction back to MySQL
        redisTemplate.opsForValue().set(RedisQuotaEngine.balanceKey(testTenantId), "810000");
        assertTrue(walletService.syncAllDriftedWallets() >= 1);
        WalletService.WalletSnapshot syncedSnap = walletService.getWalletSnapshot(testTenantId);
        assertEquals(810_000L, syncedSnap.mysqlBalanceMicroUsd());
        assertTrue(syncedSnap.aligned());
    }
}
