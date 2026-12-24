package com.quotaflow.billing;

import com.quotaflow.billing.client.LedgerServiceClient;
import com.quotaflow.billing.config.FeignMdcTraceInterceptor;
import com.quotaflow.billing.config.MdcRequestTraceFilter;
import com.quotaflow.billing.controller.BillingExceptionHandler;
import com.quotaflow.billing.controller.ChatCompletionController;
import com.quotaflow.billing.service.BillingEventPublisher;
import com.quotaflow.billing.service.BillingMetrics;
import com.quotaflow.billing.service.BillingOutboxRelayService;
import com.quotaflow.billing.service.RedisQuotaEngine;
import com.quotaflow.billing.service.ChatCompletionProxyService;
import com.quotaflow.billing.service.WalletReconciliationService;
import com.quotaflow.billing.service.WalletService;
import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.dto.TenantLedgerTotals;
import com.quotaflow.common.event.ReserveTimeoutEvent;
import com.quotaflow.common.event.UsageSettledEvent;
import com.quotaflow.common.openai.ChatCompletionRequest;
import feign.RequestTemplate;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BillingProductionGuardsTest {

    @Mock
    private RabbitTemplate rabbitTemplate;
    @Mock
    private WalletService walletService;
    @Mock
    private LedgerServiceClient ledgerServiceClient;
    @Mock
    private BillingOutboxRelayService outboxRelayService;
    @Mock
    private ChatCompletionProxyService proxyService;

    private UsageSettledEvent sampleUsageEvent(String reqId) {
        return new UsageSettledEvent(
                reqId, 1L, 1L, "gpt-6.1-sol", "mock-primary",
                40, 60, 100, 500L, 120L, 9_999_880L, 1_000_000L, 35L, "SUCCEEDED", Instant.now()
        );
    }

    @Test
    void publisherSucceedsWhenRabbitMqBrokerAcksAndRejectsOnNackOrUnroutableReturn() {
        BillingEventPublisher publisher = new BillingEventPublisher(rabbitTemplate);

        // 1) Broker ACK + no returned message -> succeeds and sets AMQP trace headers
        AtomicReference<Message> capturedMsg = new AtomicReference<>();
        doAnswer(inv -> {
            MessagePostProcessor mpp = inv.getArgument(3);
            CorrelationData cd = inv.getArgument(4);
            capturedMsg.set(mpp.postProcessMessage(new Message(new byte[0], new MessageProperties())));
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).convertAndSend(
                eq(QuotaFlowConstants.MQ_EVENTS_EXCHANGE),
                eq(QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY),
                any(UsageSettledEvent.class),
                any(MessagePostProcessor.class),
                any(CorrelationData.class)
        );

        publisher.publishUsageSettledOrThrow(sampleUsageEvent("req-ack-1"));
        assertEquals("req-ack-1", capturedMsg.get().getMessageProperties().getHeader(QuotaFlowConstants.HEADER_REQUEST_ID));
        assertEquals("1", capturedMsg.get().getMessageProperties().getHeader(QuotaFlowConstants.HEADER_TENANT_ID));

        // 2) Broker NACK -> MUST throw so Outbox keeps row PENDING for retry
        doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(4);
            cd.getFuture().complete(new CorrelationData.Confirm(false, "disk alarm"));
            return null;
        }).when(rabbitTemplate).convertAndSend(
                eq(QuotaFlowConstants.MQ_EVENTS_EXCHANGE),
                eq(QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY),
                any(UsageSettledEvent.class),
                any(MessagePostProcessor.class),
                any(CorrelationData.class)
        );
        IllegalStateException nackEx = assertThrows(IllegalStateException.class,
                () -> publisher.publishUsageSettledOrThrow(sampleUsageEvent("req-nack-1")));
        assertTrue(nackEx.getMessage().contains("NACK"));

        // 3) Broker ACK but unroutable ReturnedMessage -> MUST throw
        doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(4);
            cd.setReturned(new ReturnedMessage(new Message(new byte[0]), 312, "NO_ROUTE", "ex", "rk"));
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitTemplate).convertAndSend(
                eq(QuotaFlowConstants.MQ_EVENTS_EXCHANGE),
                eq(QuotaFlowConstants.MQ_USAGE_SETTLED_ROUTING_KEY),
                any(UsageSettledEvent.class),
                any(MessagePostProcessor.class),
                any(CorrelationData.class)
        );
        IllegalStateException unroutableEx = assertThrows(IllegalStateException.class,
                () -> publisher.publishUsageSettledOrThrow(sampleUsageEvent("req-unroutable-1")));
        assertTrue(unroutableEx.getMessage().contains("unroutable"));
    }

    @Test
    void publishReserveDelayGuardSwallowsTransientBrokerFailure() {
        BillingEventPublisher publisher = new BillingEventPublisher(rabbitTemplate);
        doThrow(new RuntimeException("RabbitMQ down")).when(rabbitTemplate)
                .convertAndSend(any(String.class), any(String.class), any(Object.class), any(MessagePostProcessor.class), any(CorrelationData.class));

        // Should log warning and not crash the main request pipeline
        publisher.publishReserveDelayGuard(new ReserveTimeoutEvent("req-delay-1", 1L, 1L, "gpt-6.1-sol", 500L, Instant.now()));
    }

    @Test
    void reconciliationGuardsAutoRepairWhenOutboxHasInFlightEvents() {
        WalletReconciliationService recon = new WalletReconciliationService(walletService, ledgerServiceClient, outboxRelayService);

        when(outboxRelayService.getStats()).thenReturn(new BillingOutboxRelayService.OutboxStats(2, 1, 100, 0));
        QuotaFlowException blocked = assertThrows(QuotaFlowException.class, () -> recon.reconcileTenant(1L, true));
        assertEquals(ErrorCode.BAD_REQUEST, blocked.errorCode());
        assertTrue(blocked.getMessage().contains("3 billing outbox event(s)"));
        verify(walletService, never()).reconcileBalance(any(), any(Long.class), any(Long.class), eq(true));

        // Read-only audit (autoRepair=false) is still permitted while outbox is draining
        when(ledgerServiceClient.getTenantTotals(1L)).thenReturn(new TenantLedgerTotals(1L, 10L, 5000L));
        when(walletService.reconcileBalance(1L, 10L, 5000L, false))
                .thenReturn(new WalletService.ReconciliationReport(1L, 10000L, 10L, 5000L, 5000L, 5000L, 5000L, 0L, true, false, Instant.now()));
        assertTrue(recon.reconcileTenant(1L, false).balanced());

        // Once outbox drains (pending=0, processing=0), autoRepair=true proceeds
        when(outboxRelayService.getStats()).thenReturn(new BillingOutboxRelayService.OutboxStats(0, 0, 103, 0));
        when(walletService.reconcileBalance(1L, 10L, 5000L, true))
                .thenReturn(new WalletService.ReconciliationReport(1L, 10000L, 10L, 5000L, 5000L, 5000L, 5000L, 0L, true, true, Instant.now()));
        assertTrue(recon.reconcileTenant(1L, true).repaired());

        // Active in-flight reservations also block autoRepair to prevent overwriting frozen holds
        com.quotaflow.billing.service.RedisQuotaEngine mockQuotaEngine =
                org.mockito.Mockito.mock(com.quotaflow.billing.service.RedisQuotaEngine.class);
        when(mockQuotaEngine.countActiveReservations(1L)).thenReturn(2L);
        WalletReconciliationService guardedRecon = new WalletReconciliationService(
                walletService, ledgerServiceClient, outboxRelayService, mockQuotaEngine
        );
        QuotaFlowException reserveBlocked = assertThrows(QuotaFlowException.class,
                () -> guardedRecon.reconcileTenant(1L, true));
        assertEquals(ErrorCode.BAD_REQUEST, reserveBlocked.errorCode());
        assertTrue(reserveBlocked.getMessage().contains("2 in-flight reservation(s)"));
    }

    @Test
    void scheduledSyncSwallowsErrorsGracefully() {
        WalletReconciliationService recon = new WalletReconciliationService(walletService, ledgerServiceClient, outboxRelayService);
        when(walletService.syncAllDriftedWallets()).thenThrow(new RuntimeException("transient redis error"));
        recon.scheduledSyncDriftedWallets(); // must not throw
    }

    @Test
    void billingMetricsRecordsGoldenSignalsPartialProtectionAndOutboxGauges() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        when(outboxRelayService.getStats()).thenReturn(new BillingOutboxRelayService.OutboxStats(4, 0, 50, 1));
        BillingMetrics metrics = new BillingMetrics(registry, outboxRelayService);

        metrics.recordSettlement("deepseek-flash", "deepseek-live", "PARTIAL", 420L, 100, 35, 88L, true);
        metrics.recordQuotaRejected("deepseek-flash");
        metrics.recordUpstreamFailure("gpt-6.1-sol");

        assertEquals(1.0, registry.counter("quotaflow_chat_requests_total",
                "model", "deepseek-flash", "channel", "deepseek-live", "status", "PARTIAL").count());
        assertEquals(88.0, registry.counter("quotaflow_partial_disconnect_protected_micro_usd_total",
                "model", "deepseek-flash").count());
        assertEquals(100.0, registry.counter("quotaflow_tokens_total",
                "model", "deepseek-flash", "type", "prompt").count());
        assertEquals(35.0, registry.counter("quotaflow_tokens_total",
                "model", "deepseek-flash", "type", "completion").count());
        assertEquals(1.0, registry.counter("quotaflow_chat_requests_total",
                "model", "deepseek-flash", "channel", "none", "status", "REJECTED_QUOTA").count());
        assertEquals(4.0, registry.get("quotaflow_outbox_pending").gauge().value());
        assertEquals(1.0, registry.get("quotaflow_outbox_failed").gauge().value());
    }

    @Test
    void billingExceptionHandlerResetsSseContentTypeToJsonOnPreFirstByteFailure() {
        BillingExceptionHandler handler = new BillingExceptionHandler();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(QuotaFlowConstants.HEADER_REQUEST_ID, "req-sse-fail");
        MockHttpServletResponse res = new MockHttpServletResponse();
        res.setContentType("text/event-stream;charset=UTF-8");

        ResponseEntity<ApiResponse<Void>> entity = handler.handleQuotaFlow(
                new QuotaFlowException(ErrorCode.UPSTREAM_UNAVAILABLE, "All channels down"), req, res
        );
        assertEquals(502, entity.getStatusCode().value());
        assertEquals(MediaType.APPLICATION_JSON, entity.getHeaders().getContentType());
        assertTrue(res.getContentType() != null && res.getContentType().startsWith(MediaType.APPLICATION_JSON_VALUE));
        assertEquals("req-sse-fail", entity.getBody().requestId());
    }

    @Test
    void chatControllerRejectsMissingTenantHeadersWith401() {
        ChatCompletionController controller = new ChatCompletionController(proxyService);
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-6.1-sol", List.of(new ChatCompletionRequest.Message("user", "hi")), 32, 0.0, false, null
        );
        QuotaFlowException ex = assertThrows(QuotaFlowException.class, () ->
                controller.chatCompletions(null, null, 60000, 0, 1000L, "req-unauth", null, req, new MockHttpServletResponse())
        );
        assertEquals(ErrorCode.UNAUTHORIZED, ex.errorCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisQuotaEngineActiveSummaryUsesLuaAndFailsClosed() {
        org.springframework.data.redis.core.StringRedisTemplate redis =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.StringRedisTemplate.class);
        RedisQuotaEngine engine = new RedisQuotaEngine(redis, 3600L);

        when(redis.execute(
                org.mockito.ArgumentMatchers.any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.eq(List.of(RedisQuotaEngine.activeReserveKey(7L))),
                org.mockito.ArgumentMatchers.eq(QuotaFlowConstants.REDIS_RESERVE_PREFIX)
        )).thenReturn(List.of(2L, 4500L));

        assertEquals(2L, engine.countActiveReservations(7L));
        when(redis.execute(
                org.mockito.ArgumentMatchers.any(org.springframework.data.redis.core.script.RedisScript.class),
                org.mockito.ArgumentMatchers.eq(List.of(RedisQuotaEngine.activeReserveKey(7L))),
                org.mockito.ArgumentMatchers.eq(QuotaFlowConstants.REDIS_RESERVE_PREFIX)
        )).thenThrow(new IllegalStateException("redis down"));

        assertThrows(IllegalStateException.class, () -> engine.sumActiveReservedMicroUsd(7L));
    }

    @Test
    void feignInterceptorAndMdcFilterPropagateAndCleanTraceHeaders() throws Exception {
        MDC.put(QuotaFlowConstants.MDC_REQUEST_ID, "req-feign-99");
        MDC.put(QuotaFlowConstants.MDC_TENANT_ID, "7");
        try {
            FeignMdcTraceInterceptor interceptor = new FeignMdcTraceInterceptor();
            RequestTemplate template = new RequestTemplate();
            interceptor.apply(template);
            assertTrue(template.headers().get(QuotaFlowConstants.HEADER_REQUEST_ID).contains("req-feign-99"));
            assertTrue(template.headers().get(QuotaFlowConstants.HEADER_TENANT_ID).contains("7"));
        } finally {
            MDC.clear();
        }

        MdcRequestTraceFilter filter = new MdcRequestTraceFilter();
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader(QuotaFlowConstants.HEADER_REQUEST_ID, "req-bill-mdc");
        req.addHeader(QuotaFlowConstants.HEADER_TENANT_ID, "3");
        AtomicReference<String> inside = new AtomicReference<>();
        filter.doFilter(req, new MockHttpServletResponse(), (r, s) -> inside.set(MDC.get(QuotaFlowConstants.MDC_REQUEST_ID)));
        assertEquals("req-bill-mdc", inside.get());
        assertNull(MDC.get(QuotaFlowConstants.MDC_REQUEST_ID));
    }
}
