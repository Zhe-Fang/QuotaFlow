package com.quotaflow.billing.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.quotaflow.billing.entity.BillingOutboxEntity;
import com.quotaflow.billing.repository.BillingOutboxRepository;
import com.quotaflow.common.event.UsageSettledEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingOutboxRelayServiceTest {

    @Mock
    private BillingOutboxRepository outboxRepository;
    @Mock
    private BillingEventPublisher eventPublisher;

    private BillingOutboxRelayService relayService;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        relayService = new BillingOutboxRelayService(outboxRepository, eventPublisher, objectMapper);
    }

    private UsageSettledEvent sampleEvent(String reqId) {
        return new UsageSettledEvent(
                reqId, 1L, 1L, "gpt-4o-mini", "mock-primary",
                50, 40, 90, 500L, 32L, 9_999_968L, 2_000_000L, 18L, "SUCCEEDED", Instant.now()
        );
    }

    @Test
    void persistsOutboxRowAndMarksSentWhenPublishSucceeds() {
        when(outboxRepository.save(any(BillingOutboxEntity.class))).thenAnswer(inv -> inv.getArgument(0));
        doNothing().when(eventPublisher).publishUsageSettledOrThrow(any());

        relayService.enqueueAndPublish(sampleEvent("req-outbox-1"));

        verify(outboxRepository, times(2)).save(any(BillingOutboxEntity.class));
        verify(eventPublisher).publishUsageSettledOrThrow(any());
    }

    @Test
    void keepsRowPendingWithBackoffWhenRabbitMqIsDownThenSendsOnRelayRetry() throws Exception {
        UsageSettledEvent event = sampleEvent("req-outbox-retry");
        BillingOutboxEntity saved = new BillingOutboxEntity();
        saved.setRequestId("req-outbox-retry");
        saved.setPayloadJson(objectMapper.writeValueAsString(event));
        saved.setStatus("PENDING");

        when(outboxRepository.save(any(BillingOutboxEntity.class))).thenReturn(saved);
        doThrow(new RuntimeException("Broker unavailable")).when(eventPublisher).publishUsageSettledOrThrow(any());

        relayService.enqueueAndPublish(event);
        assertEquals("PENDING", saved.getStatus());
        assertEquals(1, saved.getRetryCount());

        // Now RabbitMQ recovers -> scheduled relay marks SENT
        doNothing().when(eventPublisher).publishUsageSettledOrThrow(any());
        when(outboxRepository.findTop50ByStatusAndNextRetryAtLessThanEqualOrderByIdAsc(any(), any()))
                .thenReturn(List.of(saved));

        relayService.relayPendingEvents();
        assertEquals("SENT", saved.getStatus());
    }
}
