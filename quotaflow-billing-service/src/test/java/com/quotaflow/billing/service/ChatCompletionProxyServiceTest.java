package com.quotaflow.billing.service;

import com.quotaflow.billing.client.TenantServiceClient;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.dto.ModelRouteInfo;
import com.quotaflow.common.dto.UpstreamChannelInfo;
import com.quotaflow.common.event.ReserveTimeoutEvent;
import com.quotaflow.common.event.UsageSettledEvent;
import com.quotaflow.common.openai.ChatCompletionRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ChatCompletionProxyServiceTest {

    @Mock
    private TenantServiceClient tenantServiceClient;
    @Mock
    private RedisQuotaEngine quotaEngine;
    @Mock
    private WalletService walletService;
    @Mock
    private BillingEventPublisher eventPublisher;
    @Mock
    private BillingOutboxRelayService outboxRelayService;

    private ChatCompletionProxyService proxyService;
    private ModelRouteInfo defaultRoute;

    @BeforeEach
    void setUp() {
        proxyService = new ChatCompletionProxyService(
                tenantServiceClient,
                quotaEngine,
                walletService,
                new UpstreamProxyClient(),
                eventPublisher,
                outboxRelayService
        );
        defaultRoute = new ModelRouteInfo(
                "gpt-4o-mini",
                150L,
                600L,
                512,
                List.of(
                        new UpstreamChannelInfo(1L, "mock-primary", "mock://primary", "tok", 1, 5000, true),
                        new UpstreamChannelInfo(2L, "mock-backup", "mock://backup", "tok", 2, 5000, true)
                )
        );
    }

    @Test
    void reservesCallsUpstreamSettlesAndPublishesUsageEvent() {
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatCompletionRequest.Message("user", "Analyze Q4 revenue spike")),
                256,
                0.2,
                false,
                "datapilot"
        );
        when(quotaEngine.tryAcquireIdempotencyKey(1L, "idem-1", "req-1")).thenReturn(true);
        when(tenantServiceClient.getModelRoute("gpt-4o-mini")).thenReturn(defaultRoute);
        when(quotaEngine.reserve(eq(1L), eq("req-1"), anyLong()))
                .thenReturn(new RedisQuotaEngine.ReserveResult(1, 9_800_000L));
        when(quotaEngine.settle(eq(1L), eq("req-1"), anyLong()))
                .thenReturn(new RedisQuotaEngine.SettleResult(true, 9_999_950L));

        ChatCompletionProxyService.ProxyExecutionResult result =
                proxyService.executeChatCompletion(1L, 1L, 2_000_000L, "req-1", "idem-1", req);

        assertEquals("mock-primary", result.channelName());
        assertEquals(9_999_950L, result.balanceAfterMicroUsd());
        verify(eventPublisher).publishReserveDelayGuard(any(ReserveTimeoutEvent.class));

        ArgumentCaptor<UsageSettledEvent> eventCaptor = ArgumentCaptor.forClass(UsageSettledEvent.class);
        verify(outboxRelayService).enqueueAndPublish(eventCaptor.capture());
        assertEquals("req-1", eventCaptor.getValue().requestId());
        assertEquals("mock-primary", eventCaptor.getValue().channelName());
        assertEquals("SUCCEEDED", eventCaptor.getValue().status());
    }

    @Test
    void failsOverToBackupChannelWhenPrimaryFails() {
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatCompletionRequest.Message("user", "[SIMULATE_PRIMARY_FAIL] check failover")),
                128,
                0.0,
                false,
                "datapilot"
        );
        when(quotaEngine.tryAcquireIdempotencyKey(1L, null, "req-2")).thenReturn(true);
        when(tenantServiceClient.getModelRoute("gpt-4o-mini")).thenReturn(defaultRoute);
        when(quotaEngine.reserve(eq(1L), eq("req-2"), anyLong()))
                .thenReturn(new RedisQuotaEngine.ReserveResult(1, 9_900_000L));
        when(quotaEngine.settle(eq(1L), eq("req-2"), anyLong()))
                .thenReturn(new RedisQuotaEngine.SettleResult(true, 9_999_900L));

        ChatCompletionProxyService.ProxyExecutionResult result =
                proxyService.executeChatCompletion(1L, 1L, 2_000_000L, "req-2", null, req);

        assertEquals("mock-backup", result.channelName());
        verify(quotaEngine, never()).rollback(any(), any());
    }

    @Test
    void rollsBackFrozenQuotaImmediatelyWhenAllUpstreamsFail() {
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatCompletionRequest.Message("user", "[SIMULATE_ALL_FAIL] trigger rollback")),
                128,
                0.0,
                false,
                "datapilot"
        );
        when(quotaEngine.tryAcquireIdempotencyKey(1L, null, "req-3")).thenReturn(true);
        when(tenantServiceClient.getModelRoute("gpt-4o-mini")).thenReturn(defaultRoute);
        when(quotaEngine.reserve(eq(1L), eq("req-3"), anyLong()))
                .thenReturn(new RedisQuotaEngine.ReserveResult(1, 9_900_000L));
        when(quotaEngine.rollback(1L, "req-3"))
                .thenReturn(new RedisQuotaEngine.RollbackResult(true, 10_000_000L));

        QuotaFlowException ex = assertThrows(
                QuotaFlowException.class,
                () -> proxyService.executeChatCompletion(1L, 1L, 2_000_000L, "req-3", null, req)
        );

        assertEquals(ErrorCode.UPSTREAM_UNAVAILABLE, ex.errorCode());
        verify(quotaEngine).rollback(1L, "req-3");
        verify(outboxRelayService, never()).enqueueAndPublish(any());
    }

    @Test
    void streamsSseChunksSettlesExactUsageAndEnqueuesOutbox() {
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatCompletionRequest.Message("user", "Stream DataPilot analysis")),
                128,
                0.2,
                true,
                "datapilot"
        );
        when(quotaEngine.tryAcquireIdempotencyKey(1L, "sse-1", "req-sse-1")).thenReturn(true);
        when(tenantServiceClient.getModelRoute("gpt-4o-mini")).thenReturn(defaultRoute);
        when(quotaEngine.reserve(eq(1L), eq("req-sse-1"), anyLong()))
                .thenReturn(new RedisQuotaEngine.ReserveResult(1, 9_900_000L));
        when(quotaEngine.settle(eq(1L), eq("req-sse-1"), anyLong()))
                .thenReturn(new RedisQuotaEngine.SettleResult(true, 9_999_950L));

        ChatCompletionProxyService.PreparedReservation prep =
                proxyService.prepareReservation(1L, 1L, 2_000_000L, "req-sse-1", "sse-1", req);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        proxyService.executeStreamingCompletion(prep, req, out);

        String sseText = out.toString(java.nio.charset.StandardCharsets.UTF_8);
        org.junit.jupiter.api.Assertions.assertTrue(sseText.contains("chat.completion.chunk"));
        org.junit.jupiter.api.Assertions.assertTrue(sseText.contains("data: [DONE]"));
        verify(outboxRelayService).enqueueAndPublish(any(UsageSettledEvent.class));
    }

    @Test
    void settlesPartialTokensWhenClientDisconnectsMidStreamWithoutRollback() {
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatCompletionRequest.Message("user", "Long streaming response interrupted by client")),
                128,
                0.2,
                true,
                "datapilot"
        );
        when(quotaEngine.tryAcquireIdempotencyKey(1L, "sse-abort", "req-sse-abort")).thenReturn(true);
        when(tenantServiceClient.getModelRoute("gpt-4o-mini")).thenReturn(defaultRoute);
        when(quotaEngine.reserve(eq(1L), eq("req-sse-abort"), anyLong()))
                .thenReturn(new RedisQuotaEngine.ReserveResult(1, 9_900_000L));
        when(quotaEngine.settle(eq(1L), eq("req-sse-abort"), anyLong()))
                .thenReturn(new RedisQuotaEngine.SettleResult(true, 9_999_980L));

        ChatCompletionProxyService.PreparedReservation prep =
                proxyService.prepareReservation(1L, 1L, 2_000_000L, "req-sse-abort", "sse-abort", req);

        // Simulate client closing the HTTP connection after receiving 2 SSE chunks
        java.io.OutputStream abortingStream = new java.io.OutputStream() {
            int writes = 0;

            @Override
            public void write(int b) {}

            @Override
            public void write(byte[] b, int off, int len) throws java.io.IOException {
                writes++;
                if (writes > 2) {
                    throw new java.io.IOException("Broken pipe (simulated ClientAbortException)");
                }
            }
        };

        ChatCompletionProxyService.StreamSettlementOutcome outcome =
                proxyService.executeStreamingCompletion(prep, req, abortingStream);

        org.junit.jupiter.api.Assertions.assertTrue(outcome.clientDisconnected());
        org.junit.jupiter.api.Assertions.assertTrue(outcome.actualCostMicroUsd() > 0L);
        verify(quotaEngine, never()).rollback(any(), any());
        org.mockito.ArgumentCaptor<UsageSettledEvent> eventCaptor =
                org.mockito.ArgumentCaptor.forClass(UsageSettledEvent.class);
        verify(outboxRelayService).enqueueAndPublish(eventCaptor.capture());
        assertEquals("PARTIAL", eventCaptor.getValue().status());
        org.junit.jupiter.api.Assertions.assertTrue(eventCaptor.getValue().completionTokens() > 0);
    }

    @Test
    void rejectsRequestWith402WhenQuotaInsufficient() {
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatCompletionRequest.Message("user", "hello")),
                256,
                0.0,
                false,
                "datapilot"
        );
        when(quotaEngine.tryAcquireIdempotencyKey(2L, null, "req-4")).thenReturn(true);
        when(tenantServiceClient.getModelRoute("gpt-4o-mini")).thenReturn(defaultRoute);
        when(quotaEngine.reserve(eq(2L), eq("req-4"), anyLong()))
                .thenReturn(new RedisQuotaEngine.ReserveResult(-1, 10L));

        QuotaFlowException ex = assertThrows(
                QuotaFlowException.class,
                () -> proxyService.executeChatCompletion(2L, 2L, 1_000_000L, "req-4", null, req)
        );

        assertEquals(ErrorCode.INSUFFICIENT_QUOTA, ex.errorCode());
        verify(eventPublisher, never()).publishReserveDelayGuard(any());
    }

    @Test
    void rejectsDuplicateIdempotencyKeyBeforeReserve() {
        ChatCompletionRequest req = new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatCompletionRequest.Message("user", "retry")),
                128,
                0.0,
                false,
                "datapilot"
        );
        when(quotaEngine.tryAcquireIdempotencyKey(1L, "dup-key", "req-5")).thenReturn(false);

        QuotaFlowException ex = assertThrows(
                QuotaFlowException.class,
                () -> proxyService.executeChatCompletion(1L, 1L, 2_000_000L, "req-5", "dup-key", req)
        );

        assertEquals(ErrorCode.DUPLICATE_REQUEST, ex.errorCode());
        verify(tenantServiceClient, never()).getModelRoute(any());
    }
}
