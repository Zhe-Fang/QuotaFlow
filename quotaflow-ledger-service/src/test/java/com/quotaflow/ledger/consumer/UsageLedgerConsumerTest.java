package com.quotaflow.ledger.consumer;

import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.event.UsageSettledEvent;
import com.quotaflow.ledger.entity.AlertRecordEntity;
import com.quotaflow.ledger.entity.UsageLedgerEntity;
import com.quotaflow.ledger.repository.AlertRecordRepository;
import com.quotaflow.ledger.repository.UsageLedgerRepository;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.time.Instant;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class UsageLedgerConsumerTest {

    @Mock
    private UsageLedgerRepository ledgerRepository;
    @Mock
    private AlertRecordRepository alertRepository;
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOperations;
    @Mock
    private Channel channel;

    private UsageLedgerConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new UsageLedgerConsumer(ledgerRepository, alertRepository, redisTemplate, 300L);
    }

    private UsageSettledEvent sampleEvent(String requestId, long balanceAfter, long threshold) {
        return new UsageSettledEvent(
                requestId, 1L, 1L, "gpt-4o-mini", "mock-primary",
                100, 50, 150, 1000L, 45L, balanceAfter, threshold, 25L, "SUCCEEDED", Instant.now()
        );
    }

    @Test
    void persistsLedgerEmitsLowBalanceAlertAndAcksMessage() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq(QuotaFlowConstants.REDIS_LEDGER_DEDUP_PREFIX + "req-1"), eq("1"), any(Duration.class)))
                .thenReturn(true);
        when(valueOperations.setIfAbsent(eq(QuotaFlowConstants.REDIS_ALERT_COOLDOWN_PREFIX + "1"), eq("req-1"), eq(Duration.ofSeconds(300))))
                .thenReturn(true);

        consumer.onUsageSettled(sampleEvent("req-1", 500_000L, 1_000_000L), channel, 7L);

        verify(ledgerRepository).save(any(UsageLedgerEntity.class));
        verify(alertRepository).save(any(AlertRecordEntity.class));
        verify(channel).basicAck(7L, false);
    }

    @Test
    void ignoresDuplicateRedeliveryInRedisDedupAndStillAcks() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq(QuotaFlowConstants.REDIS_LEDGER_DEDUP_PREFIX + "req-dup"), eq("1"), any(Duration.class)))
                .thenReturn(false);

        consumer.onUsageSettled(sampleEvent("req-dup", 5_000_000L, 1_000_000L), channel, 8L);

        verify(ledgerRepository, never()).save(any());
        verify(channel).basicAck(8L, false);
    }

    @Test
    void acksDuplicateCaughtByDatabaseUniqueConstraint() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq(QuotaFlowConstants.REDIS_LEDGER_DEDUP_PREFIX + "req-dbdup"), eq("1"), any(Duration.class)))
                .thenReturn(true);
        when(ledgerRepository.save(any())).thenThrow(new DataIntegrityViolationException("uk_request_id"));

        consumer.onUsageSettled(sampleEvent("req-dbdup", 5_000_000L, 1_000_000L), channel, 9L);

        verify(channel).basicAck(9L, false);
        verify(channel, never()).basicNack(9L, false, false);
    }

    @Test
    void nacksWithoutRequeueToRouteUnexpectedFailureToDlq() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(any(), any(), any(Duration.class))).thenReturn(true);
        when(ledgerRepository.save(any())).thenThrow(new RuntimeException("DB down"));

        consumer.onUsageSettled(sampleEvent("req-err", 5_000_000L, 1_000_000L), channel, 10L);

        verify(channel).basicNack(10L, false, false);
    }

    @Test
    void routesNonDuplicateDataIntegrityTruncationToDlqInsteadOfSilentlyAcking() throws Exception {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq(QuotaFlowConstants.REDIS_LEDGER_DEDUP_PREFIX + "req-trunc"), eq("1"), any(Duration.class)))
                .thenReturn(true);
        when(ledgerRepository.save(any()))
                .thenThrow(new DataIntegrityViolationException("Data truncation: Data too long for column 'model_name'"));

        consumer.onUsageSettled(sampleEvent("req-trunc", 5_000_000L, 1_000_000L), channel, 11L);

        verify(redisTemplate).delete(QuotaFlowConstants.REDIS_LEDGER_DEDUP_PREFIX + "req-trunc");
        verify(channel).basicNack(11L, false, false);
        verify(channel, never()).basicAck(11L, false);
    }
}
