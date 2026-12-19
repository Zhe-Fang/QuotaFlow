package com.quotaflow.ledger;

import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.event.ReserveTimeoutEvent;
import com.quotaflow.common.event.UsageSettledEvent;
import com.quotaflow.ledger.controller.LedgerQueryController;
import com.quotaflow.ledger.repository.AlertRecordRepository;
import com.quotaflow.ledger.repository.UsageLedgerRepository;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Real RabbitMQ + Real Redis + Real MySQL integration test for ledger idempotency,
 * low-balance alert cooldown, and orphaned reservation timeout auto-rollback.
 */
@SpringBootTest(properties = "spring.cloud.nacos.discovery.enabled=false")
class LedgerRabbitMqAndDelayRollbackIT {

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private UsageLedgerRepository ledgerRepository;

    @Autowired
    private AlertRecordRepository alertRepository;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private LedgerQueryController ledgerQueryController;

    @Test
    void deduplicatesRedeliveredUsageEventAndEnforcesLowBalanceAlertCooldown() throws Exception {
        long testTenantId = 950_000L + (System.nanoTime() % 40_000L);
        String reqId = "it-mq-dedup-" + UUID.randomUUID();
        UsageSettledEvent event = new UsageSettledEvent(
                reqId, testTenantId, 1L, "gpt-4o-mini", "mock-primary",
                40, 60, 100, 300L, 42L, 400_000L, 1_000_000L, 19L, "SUCCEEDED", Instant.now()
        );

        // Publish the exact same event 3 times -> must result in exactly 1 ledger row & 1 alert
        for (int i = 0; i < 3; i++) {
            rabbitTemplate.convertAndSend(
                    QuotaFlowConstants.MQ_EVENTS_EXCHANGE,
                    QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY,
                    event
            );
        }

        // Publish a second distinct low-balance event for the same tenant -> alert cooldown must suppress 2nd alert
        UsageSettledEvent secondLowBalance = new UsageSettledEvent(
                "it-mq-cool-" + UUID.randomUUID(), testTenantId, 1L, "gpt-4o-mini", "mock-primary",
                40, 60, 100, 300L, 42L, 399_958L, 1_000_000L, 15L, "SUCCEEDED", Instant.now()
        );
        rabbitTemplate.convertAndSend(
                QuotaFlowConstants.MQ_EVENTS_EXCHANGE,
                QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY,
                secondLowBalance
        );

        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            if (ledgerRepository.findTop50ByTenantIdOrderByOccurredAtDesc(testTenantId).size() >= 2) {
                break;
            }
            Thread.sleep(150);
        }
        Thread.sleep(400);

        long matchingFirst = ledgerRepository.findTop50ByTenantIdOrderByOccurredAtDesc(testTenantId).stream()
                .filter(r -> reqId.equals(r.getRequestId()))
                .count();
        long lowBalanceAlerts = alertRepository.findTop30ByTenantIdOrderByCreatedAtDesc(testTenantId).stream()
                .filter(a -> "LOW_BALANCE".equals(a.getAlertType()))
                .count();

        assertEquals(1L, matchingFirst, "3 duplicate deliveries must produce exactly 1 ledger row");
        assertEquals(1L, lowBalanceAlerts, "Redis cooldown must allow only 1 low-balance alert");
    }

    @Test
    void rollsBackOrphanedReservationAndRecordsTimeoutAlert() throws Exception {
        long testTenantId = 960_000L + (System.nanoTime() % 30_000L);
        String reqId = "it-orphan-" + UUID.randomUUID();
        String balKey = QuotaFlowConstants.REDIS_BALANCE_PREFIX + testTenantId;
        String resKey = QuotaFlowConstants.REDIS_RESERVE_PREFIX + reqId;

        // Simulate billing-service crashing right after reserving 2500 microUSD
        redisTemplate.opsForValue().set(balKey, "97500");
        redisTemplate.opsForHash().putAll(resKey, Map.of(
                "tenantId", String.valueOf(testTenantId),
                "reserved", "2500",
                "status", "RESERVED"
        ));

        ReserveTimeoutEvent timeoutEvent = new ReserveTimeoutEvent(
                reqId, testTenantId, 1L, "gpt-4o-mini", 2500L, Instant.now()
        );
        rabbitTemplate.convertAndSend(
                QuotaFlowConstants.MQ_RESERVE_TIMEOUT_EXCHANGE,
                QuotaFlowConstants.MQ_RESERVE_TIMEOUT_ROUTING_KEY,
                timeoutEvent
        );

        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            if ("100000".equals(redisTemplate.opsForValue().get(balKey))) {
                break;
            }
            Thread.sleep(150);
        }

        assertEquals("100000", redisTemplate.opsForValue().get(balKey), "Orphaned reservation must be refunded");
        assertEquals("ROLLED_BACK_TIMEOUT", redisTemplate.opsForHash().get(resKey, "status"));
        assertTrue(alertRepository.findTop30ByTenantIdOrderByCreatedAtDesc(testTenantId).stream()
                .anyMatch(a -> "RESERVE_TIMEOUT_ROLLBACK".equals(a.getAlertType())));
    }

    @Test
    void replaysDeadLetteredUsageEventBackIntoLedger() throws Exception {
        long testTenantId = 970_000L + (System.nanoTime() % 20_000L);
        String reqId = "it-dlq-replay-" + UUID.randomUUID();
        UsageSettledEvent deadEvent = new UsageSettledEvent(
                reqId, testTenantId, 1L, "deepseek-flash", "mock-primary",
                50, 25, 75, 400L, 35L, 999_965L, 1_000_000L, 44L, "PARTIAL", Instant.now()
        );

        // Route a message directly into the Dead-Letter Queue (simulating transient DB failure)
        rabbitTemplate.convertAndSend(
                QuotaFlowConstants.MQ_DLQ_EXCHANGE,
                QuotaFlowConstants.MQ_USAGE_DLQ_ROUTING_KEY,
                deadEvent
        );
        Thread.sleep(300);

        assertTrue(ledgerQueryController.dlqStats("it-dlq-stats").data().deadLetterCount() >= 1);

        LedgerQueryController.DlqReplayResult replay =
                ledgerQueryController.replayDlq(20, "it-dlq-replay").data();
        assertTrue(replay.replayed() >= 1);

        long deadline = System.currentTimeMillis() + 10_000L;
        while (System.currentTimeMillis() < deadline) {
            boolean persisted = ledgerRepository.findTop50ByTenantIdOrderByOccurredAtDesc(testTenantId).stream()
                    .anyMatch(r -> reqId.equals(r.getRequestId()) && "PARTIAL".equals(r.getStatus()));
            if (persisted) {
                return;
            }
            Thread.sleep(150);
        }
        assertTrue(ledgerRepository.findTop50ByTenantIdOrderByOccurredAtDesc(testTenantId).stream()
                .anyMatch(r -> reqId.equals(r.getRequestId()) && "PARTIAL".equals(r.getStatus())),
                "Replayed DLQ event must be consumed and persisted with PARTIAL status");
    }
}
