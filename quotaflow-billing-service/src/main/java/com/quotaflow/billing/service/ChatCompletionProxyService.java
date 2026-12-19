package com.quotaflow.billing.service;

import com.quotaflow.billing.client.TenantServiceClient;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.dto.ModelRouteInfo;
import com.quotaflow.common.event.ReserveTimeoutEvent;
import com.quotaflow.common.event.UsageSettledEvent;
import com.quotaflow.common.money.MicroUsd;
import com.quotaflow.common.openai.ChatCompletionRequest;
import com.quotaflow.common.openai.ChatCompletionResponse;
import feign.FeignException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.OutputStream;
import java.time.Instant;
import java.util.UUID;

/**
 * Core 6-step metering & proxy pipeline supporting both non-streaming JSON and SSE stream=true:
 * 1) Idempotency guard -> 2) OpenFeign model pricing lookup -> 3) Redis Lua atomic reserve
 * -> 4) RabbitMQ delay rollback guard -> 5) Upstream failover call/stream
 * -> 6) Redis Lua settle & Transactional Outbox publish.
 */
@Service
public class ChatCompletionProxyService {

    private static final Logger log = LoggerFactory.getLogger(ChatCompletionProxyService.class);

    private final TenantServiceClient tenantServiceClient;
    private final RedisQuotaEngine quotaEngine;
    private final WalletService walletService;
    private final UpstreamProxyClient upstreamProxyClient;
    private final BillingEventPublisher eventPublisher;
    private final BillingOutboxRelayService outboxRelayService;
    private final BillingMetrics billingMetrics;

    public ChatCompletionProxyService(
            TenantServiceClient tenantServiceClient,
            RedisQuotaEngine quotaEngine,
            WalletService walletService,
            UpstreamProxyClient upstreamProxyClient,
            BillingEventPublisher eventPublisher,
            BillingOutboxRelayService outboxRelayService
    ) {
        this(tenantServiceClient, quotaEngine, walletService, upstreamProxyClient, eventPublisher, outboxRelayService, null);
    }

    @Autowired
    public ChatCompletionProxyService(
            TenantServiceClient tenantServiceClient,
            RedisQuotaEngine quotaEngine,
            WalletService walletService,
            UpstreamProxyClient upstreamProxyClient,
            BillingEventPublisher eventPublisher,
            BillingOutboxRelayService outboxRelayService,
            BillingMetrics billingMetrics
    ) {
        this.tenantServiceClient = tenantServiceClient;
        this.quotaEngine = quotaEngine;
        this.walletService = walletService;
        this.upstreamProxyClient = upstreamProxyClient;
        this.eventPublisher = eventPublisher;
        this.outboxRelayService = outboxRelayService;
        this.billingMetrics = billingMetrics;
    }

    public ProxyExecutionResult executeChatCompletion(
            Long tenantId,
            Long apiKeyId,
            long alertThresholdMicroUsd,
            String requestId,
            String idempotencyKey,
            ChatCompletionRequest request
    ) {
        return executeChatCompletion(tenantId, apiKeyId, 60_000, alertThresholdMicroUsd, requestId, idempotencyKey, request);
    }

    public ProxyExecutionResult executeChatCompletion(
            Long tenantId,
            Long apiKeyId,
            int tpmLimit,
            long alertThresholdMicroUsd,
            String requestId,
            String idempotencyKey,
            ChatCompletionRequest request
    ) {
        PreparedReservation prep = prepareReservation(tenantId, apiKeyId, tpmLimit, alertThresholdMicroUsd, requestId, idempotencyKey, request);

        UpstreamProxyClient.UpstreamCallResult upstreamResult;
        try {
            upstreamResult = upstreamProxyClient.invokeWithFailover(prep.route().channels(), request, prep.requestId());
        } catch (Exception ex) {
            rollbackOnFailure(prep, ex);
            throw ex;
        }

        ChatCompletionResponse completion = upstreamResult.response();
        SettleSummary settled = settleAndEnqueueOutbox(
                prep,
                upstreamResult.channelName(),
                completion.usage().promptTokens(),
                completion.usage().completionTokens(),
                completion.usage().totalTokens(),
                "SUCCEEDED"
        );

        return new ProxyExecutionResult(
                prep.requestId(),
                upstreamResult.channelName(),
                settled.actualCostMicroUsd(),
                settled.balanceAfterMicroUsd(),
                completion
        );
    }

    public PreparedReservation prepareReservation(
            Long tenantId,
            Long apiKeyId,
            long alertThresholdMicroUsd,
            String requestId,
            String idempotencyKey,
            ChatCompletionRequest request
    ) {
        return prepareReservation(tenantId, apiKeyId, 60_000, alertThresholdMicroUsd, requestId, idempotencyKey, request);
    }

    public PreparedReservation prepareReservation(
            Long tenantId,
            Long apiKeyId,
            int tpmLimit,
            long alertThresholdMicroUsd,
            String requestId,
            String idempotencyKey,
            ChatCompletionRequest request
    ) {
        long startNanos = System.nanoTime();
        String resolvedRequestId = (requestId == null || requestId.isBlank())
                ? "req-" + UUID.randomUUID()
                : requestId.trim();

        // Step 1: Request idempotency protection
        if (!quotaEngine.tryAcquireIdempotencyKey(tenantId, idempotencyKey, resolvedRequestId)) {
            throw new QuotaFlowException(ErrorCode.DUPLICATE_REQUEST,
                    "Duplicate request detected for Idempotency-Key: " + idempotencyKey);
        }

        // Step 2: Fetch model pricing & prioritized channels via OpenFeign
        ModelRouteInfo route = fetchModelRoute(request.model());

        // Step 3: Reserve conservative max cost atomically in Redis Lua
        int estimatedPromptTokens = request.estimatePromptTokens();
        int maxTokens = request.maxTokens() != null && request.maxTokens() > 0
                ? request.maxTokens()
                : route.defaultMaxTokens();
        long reserveMicroUsd = MicroUsd.estimateReserveCost(
                estimatedPromptTokens,
                maxTokens,
                route.inputPricePer1kMicroUsd(),
                route.outputPricePer1kMicroUsd()
        );

        RedisQuotaEngine.ReserveResult reserveResult = reserveWithHydration(tenantId, resolvedRequestId, reserveMicroUsd);
        if (reserveResult.isInsufficientQuota()) {
            if (billingMetrics != null) {
                billingMetrics.recordQuotaRejected(route.modelName());
            }
            throw new QuotaFlowException(ErrorCode.INSUFFICIENT_QUOTA,
                    "Insufficient balance: available=" + MicroUsd.formatUsd(reserveResult.balanceMicroUsd())
                            + ", requiredReserve=" + MicroUsd.formatUsd(reserveMicroUsd));
        }
        if (!reserveResult.isSuccess()) {
            throw new QuotaFlowException(ErrorCode.DUPLICATE_REQUEST,
                    "Reservation rejected for requestId=" + resolvedRequestId + " (code=" + reserveResult.code() + ")");
        }

        // Step 4: Publish RabbitMQ delay rollback guard
        eventPublisher.publishReserveDelayGuard(new ReserveTimeoutEvent(
                resolvedRequestId,
                tenantId,
                apiKeyId,
                route.modelName(),
                reserveMicroUsd,
                Instant.now()
        ));

        return new PreparedReservation(
                resolvedRequestId, tenantId, apiKeyId, tpmLimit, alertThresholdMicroUsd, route, reserveMicroUsd, startNanos
        );
    }

    public StreamSettlementOutcome executeStreamingCompletion(
            PreparedReservation prep,
            ChatCompletionRequest request,
            OutputStream outputStream
    ) {
        try {
            UpstreamProxyClient.StreamCallResult streamResult = upstreamProxyClient.streamWithFailover(
                    prep.route().channels(), request, prep.requestId(), outputStream
            );
            SettleSummary settled = settleAndEnqueueOutbox(
                    prep,
                    streamResult.channelName(),
                    streamResult.promptTokens(),
                    streamResult.completionTokens(),
                    streamResult.totalTokens(),
                    "SUCCEEDED"
            );
            return new StreamSettlementOutcome(false, streamResult.channelName(), settled.actualCostMicroUsd(), settled.balanceAfterMicroUsd());
        } catch (ClientDisconnectDuringStreamException disconnect) {
            // Anti-free-ride settlement: client closed SSE mid-stream after upstream consumed tokens.
            // Settle actual consumed prompt + partial completion tokens and refund unused reserve.
            int partialTotal = disconnect.getPromptTokens() + disconnect.getPartialCompletionTokens();
            SettleSummary settled = settleAndEnqueueOutbox(
                    prep,
                    disconnect.getChannelName(),
                    disconnect.getPromptTokens(),
                    disconnect.getPartialCompletionTokens(),
                    partialTotal,
                    "PARTIAL"
            );
            log.warn("Client disconnected mid-stream for requestId={}, channel={}, deliveredChunks={}, "
                            + "settled partial cost={} microUSD (prevented free-ride rollback), balanceAfter={}",
                    prep.requestId(), disconnect.getChannelName(), disconnect.getChunksDelivered(),
                    settled.actualCostMicroUsd(), settled.balanceAfterMicroUsd());
            return new StreamSettlementOutcome(true, disconnect.getChannelName(), settled.actualCostMicroUsd(), settled.balanceAfterMicroUsd());
        } catch (Exception ex) {
            rollbackOnFailure(prep, ex);
            throw ex;
        }
    }

    private void rollbackOnFailure(PreparedReservation prep, Exception ex) {
        RedisQuotaEngine.RollbackResult rollback = quotaEngine.rollback(prep.tenantId(), prep.requestId());
        if (billingMetrics != null) {
            billingMetrics.recordUpstreamFailure(prep.route().modelName());
        }
        log.warn("Upstream failed for requestId={}, rolledBack={}, balanceAfter={}, cause={}",
                prep.requestId(), rollback.rolledBack(), rollback.balanceAfterMicroUsd(), ex.getMessage());
    }

    private SettleSummary settleAndEnqueueOutbox(
            PreparedReservation prep,
            String channelName,
            int promptTokens,
            int completionTokens,
            int totalTokens,
            String status
    ) {
        long actualCostMicroUsd = MicroUsd.costForTokens(
                promptTokens,
                completionTokens,
                prep.route().inputPricePer1kMicroUsd(),
                prep.route().outputPricePer1kMicroUsd()
        );
        RedisQuotaEngine.SettleResult settleResult = quotaEngine.settle(
                prep.tenantId(), prep.requestId(), actualCostMicroUsd
        );
        // Stage-2 TPM accounting: deduct actual completion_tokens from the shared Redis token bucket
        quotaEngine.deductActualCompletionTokens(prep.apiKeyId(), prep.tpmLimit(), completionTokens);

        long latencyMs = (System.nanoTime() - prep.startNanos()) / 1_000_000L;
        if (billingMetrics != null) {
            billingMetrics.recordSettlement(
                    prep.route().modelName(),
                    channelName,
                    status,
                    latencyMs,
                    promptTokens,
                    completionTokens,
                    actualCostMicroUsd,
                    "PARTIAL".equals(status)
            );
        }

        outboxRelayService.enqueueAndPublish(new UsageSettledEvent(
                prep.requestId(),
                prep.tenantId(),
                prep.apiKeyId(),
                prep.route().modelName(),
                channelName,
                promptTokens,
                completionTokens,
                totalTokens,
                prep.reserveMicroUsd(),
                actualCostMicroUsd,
                settleResult.balanceAfterMicroUsd(),
                prep.alertThresholdMicroUsd(),
                latencyMs,
                status,
                Instant.now()
        ));
        return new SettleSummary(actualCostMicroUsd, settleResult.balanceAfterMicroUsd());
    }

    private ModelRouteInfo fetchModelRoute(String modelName) {
        try {
            return tenantServiceClient.getModelRoute(modelName);
        } catch (FeignException.NotFound e) {
            throw new QuotaFlowException(ErrorCode.MODEL_NOT_FOUND, "Model not found: " + modelName);
        } catch (FeignException e) {
            throw new QuotaFlowException(ErrorCode.INTERNAL_ERROR,
                    "Failed to query tenant-service for model " + modelName + ": HTTP " + e.status());
        }
    }

    private RedisQuotaEngine.ReserveResult reserveWithHydration(Long tenantId, String requestId, long reserveMicroUsd) {
        RedisQuotaEngine.ReserveResult firstAttempt = quotaEngine.reserve(tenantId, requestId, reserveMicroUsd);
        if (firstAttempt.isBalanceMissing()) {
            walletService.ensureBalanceHydrated(tenantId);
            return quotaEngine.reserve(tenantId, requestId, reserveMicroUsd);
        }
        return firstAttempt;
    }

    public record PreparedReservation(
            String requestId,
            Long tenantId,
            Long apiKeyId,
            int tpmLimit,
            long alertThresholdMicroUsd,
            ModelRouteInfo route,
            long reserveMicroUsd,
            long startNanos
    ) {}

    private record SettleSummary(long actualCostMicroUsd, long balanceAfterMicroUsd) {}

    public record ProxyExecutionResult(
            String requestId,
            String channelName,
            long actualCostMicroUsd,
            long balanceAfterMicroUsd,
            ChatCompletionResponse response
    ) {}

    public record StreamSettlementOutcome(
            boolean clientDisconnected,
            String channelName,
            long actualCostMicroUsd,
            long balanceAfterMicroUsd
    ) {}
}
