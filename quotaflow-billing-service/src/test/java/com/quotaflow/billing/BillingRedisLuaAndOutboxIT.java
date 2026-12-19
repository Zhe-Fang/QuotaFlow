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
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

    @Autowired
    private TransactionTemplate transactionTemplate;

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

    @Test
    void outboxSkipLockedClaimsDisjointBatchesConcurrentlyInRealMysql() throws Exception {
        String prefix = "it-skip-" + UUID.randomUUID().toString().substring(0, 8) + "-";
        Instant dueTime = Instant.now().minusSeconds(60);
        List<Long> insertedIds = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            BillingOutboxEntity row = new BillingOutboxEntity();
            row.setRequestId(prefix + i);
            row.setExchangeName("quotaflow.events.exchange");
            row.setRoutingKey("usage.settled");
            row.setPayloadJson("{\"requestId\":\"" + prefix + i + "\"}");
            row.setStatus("PENDING");
            row.setNextRetryAt(dueTime);
            insertedIds.add(outboxRepository.save(row).getId());
        }

        // Two concurrent pods open overlapping DB transactions and execute SELECT ... FOR UPDATE SKIP LOCKED
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch firstLocked = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);

            Future<List<Long>> pod1Future = pool.submit(() -> transactionTemplate.execute(status -> {
                List<BillingOutboxEntity> rows =
                        outboxRepository.lockDueByStatusForUpdateSkipLocked("PENDING", Instant.now(), 3);
                firstLocked.countDown();
                try {
                    releaseFirst.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return rows.stream().map(BillingOutboxEntity::getId).toList();
            }));

            assertTrue(firstLocked.await(5, TimeUnit.SECONDS), "Pod 1 should lock its first batch");

            Future<List<Long>> pod2Future = pool.submit(() -> transactionTemplate.execute(status -> {
                List<BillingOutboxEntity> rows =
                        outboxRepository.lockDueByStatusForUpdateSkipLocked("PENDING", Instant.now(), 3);
                releaseFirst.countDown();
                return rows.stream().map(BillingOutboxEntity::getId).toList();
            }));

            List<Long> pod1Ids = pod1Future.get(10, TimeUnit.SECONDS);
            List<Long> pod2Ids = pod2Future.get(10, TimeUnit.SECONDS);

            assertEquals(3, pod1Ids.size(), "Pod 1 must claim 3 rows");
            assertEquals(3, pod2Ids.size(), "Pod 2 must skip locked rows and claim next 3 rows without blocking");
            Set<Long> combined = new HashSet<>(pod1Ids);
            combined.addAll(pod2Ids);
            assertEquals(6, combined.size(), "FOR UPDATE SKIP LOCKED must guarantee zero overlapping rows across pods");
        } finally {
            pool.shutdownNow();
            outboxRepository.deleteAllById(insertedIds);
        }
    }

    @Test
    void threeStateCircuitBreakerAllowsExactlyOneHalfOpenProbeUnderConcurrency() throws Exception {
        long channelId = 890_000L + (System.nanoTime() % 10_000L);
        healthTracker.recordFailure(channelId, "it-halfopen-ch");
        healthTracker.recordFailure(channelId, "it-halfopen-ch");
        healthTracker.recordFailure(channelId, "it-halfopen-ch");
        assertEquals(ChannelHealthTracker.CircuitState.OPEN, healthTracker.getState(channelId));

        // Simulate OPEN cooldown expiring while HALF_OPEN marker remains active
        redisTemplate.delete(ChannelHealthTracker.cooldownKey(channelId));
        assertEquals(ChannelHealthTracker.CircuitState.HALF_OPEN, healthTracker.getState(channelId));

        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger granted = new AtomicInteger(0);
        AtomicInteger rejected = new AtomicInteger(0);

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            pool.submit(() -> {
                try {
                    start.await();
                    ChannelHealthTracker.RoutePermit permit =
                            healthTracker.tryAcquirePermit(channelId, "it-probe-" + idx);
                    if (permit == ChannelHealthTracker.RoutePermit.ALLOW_HALF_OPEN_PROBE) {
                        granted.incrementAndGet();
                    } else if (permit == ChannelHealthTracker.RoutePermit.REJECT_PROBE_IN_FLIGHT) {
                        rejected.incrementAndGet();
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(10, TimeUnit.SECONDS));
        pool.shutdown();

        assertEquals(1, granted.get(), "Exactly ONE concurrent request may probe a HALF_OPEN channel");
        assertEquals(threads - 1, rejected.get(), "All other concurrent requests must fail fast to backup");

        // Probe succeeds -> circuit returns to CLOSED
        healthTracker.recordSuccess(channelId);
        assertEquals(ChannelHealthTracker.CircuitState.CLOSED, healthTracker.getState(channelId));
    }

    @Test
    void stage2TpmPostDeductUpdatesSharedRedisTokenBucket() {
        long apiKeyId = 870_000L + (System.nanoTime() % 10_000L);
        quotaEngine.deductActualCompletionTokens(apiKeyId, 5000, 1200);
        Object remainingRaw = redisTemplate.opsForHash().get("qf:tpm:" + apiKeyId, "tokens");
        assertTrue(remainingRaw != null, "TPM bucket hash must be persisted in Redis");
        double remaining = Double.parseDouble(remainingRaw.toString());
        assertTrue(remaining <= 3800.0 && remaining >= 3790.0,
                "Expected ~3800 remaining tokens after 1200 post-deduct, got " + remaining);
        redisTemplate.delete("qf:tpm:" + apiKeyId);
    }
}
