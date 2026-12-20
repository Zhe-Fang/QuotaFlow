package com.quotaflow.ledger.consumer;

import com.quotaflow.common.event.ReserveTimeoutEvent;
import com.quotaflow.ledger.entity.AlertRecordEntity;
import com.quotaflow.ledger.repository.AlertRecordRepository;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReserveTimeoutConsumerTest {

    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private AlertRecordRepository alertRepository;
    @Mock
    private Channel channel;

    private ReserveTimeoutConsumer consumer;

    @BeforeEach
    void setUp() {
        consumer = new ReserveTimeoutConsumer(redisTemplate, alertRepository);
    }

    @Test
    void recordsAlertWhenOrphanedReservationIsAutoRolledBack() throws Exception {
        ReserveTimeoutEvent event = new ReserveTimeoutEvent("req-orphan", 1L, 1L, "gpt-4o-mini", 800L, Instant.now());
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any())).thenReturn(List.of(1L, 10_000_000L));

        consumer.onReserveTimeout(event, channel, 21L);

        verify(alertRepository).save(any(AlertRecordEntity.class));
        verify(channel).basicAck(21L, false);
    }

    @Test
    void skipsAlertWhenReservationWasAlreadySettled() throws Exception {
        ReserveTimeoutEvent event = new ReserveTimeoutEvent("req-settled", 1L, 1L, "gpt-4o-mini", 800L, Instant.now());
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any())).thenReturn(List.of(0L, 9_999_500L));

        consumer.onReserveTimeout(event, channel, 22L);

        verify(alertRepository, never()).save(any());
        verify(channel).basicAck(22L, false);
    }

    @Test
    void nacksToDlqWhenRedisBalanceKeyWasEvicted() throws Exception {
        ReserveTimeoutEvent event = new ReserveTimeoutEvent("req-evicted", 1L, 1L, "gpt-4o-mini", 800L, Instant.now());
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any())).thenReturn(List.of(-2L, 0L));

        consumer.onReserveTimeout(event, channel, 23L);

        verify(alertRepository, never()).save(any());
        verify(channel).basicNack(23L, false, false);
        verify(channel, never()).basicAck(23L, false);
    }
}
