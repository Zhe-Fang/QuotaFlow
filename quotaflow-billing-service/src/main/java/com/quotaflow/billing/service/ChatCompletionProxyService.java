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

    public ChatCompletionProxyService(
            TenantServiceClient tenantServiceClient,
            RedisQuotaEngine quotaEngine,
            WalletService walletService,
            UpstreamProxyClient upstreamProxyClient,
            BillingEventPublisher eventPublisher,
            BillingOutboxRelayService outboxRelayService
    ) {
        this.tenantServiceClient = tenantServiceClient;
        this.quotaEngine = quotaEngine;
        this.walletService = walletService;
        this.upstreamProxyClient = upstreamProxyClient;
        this.eventPublisher = eventPublisher;
        this.outboxRelayService = outboxRelayService;
    }

    public ProxyExecutionResult executeChatCompletion(
            Long tenantId,
            Long apiKeyId,
            long alertThresholdMicroUsd,
            String requestId,
            String idempotencyKey,
            ChatCompletionRequest request
    ) {
        PreparedReservation prep = prepareReservation(tenantId, apiKeyId, alertThresholdMicroUsd, requestId, idempotencyKey, request);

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
                completion.usage().totalTokens()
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
                resolvedRequestId, tenantId, apiKeyId, alertThresholdMicroUsd, route, reserveMicroUsd, startNanos
        );
    }

    public void executeStreamingCompletion(
            PreparedReservation prep,
            ChatCompletionRequest request,
            OutputStream outputStream
    ) {
        try {
            UpstreamProxyClient.StreamCallResult streamResult = upstreamProxyClient.streamWithFailover(
                    prep.route().channels(), request, prep.requestId(), outputStream
            );
            settleAndEnqueueOutbox(
                    prep,
                    streamResult.channelName(),
                    streamResult.promptTokens(),
                    streamResult.completionTokens(),
                    streamResult.totalTokens()
            );
        } catch (Exception ex) {
            rollbackOnFailure(prep, ex);
            throw ex;
        }
    }

    private void rollbackOnFailure(PreparedReservation prep, Exception ex) {
        RedisQuotaEngine.RollbackResult rollback = quotaEngine.rollback(prep.tenantId(), prep.requestId());
        log.warn("Upstream failed for requestId={}, rolledBack={}, balanceAfter={}, cause={}",
                prep.requestId(), rollback.rolledBack(), rollback.balanceAfterMicroUsd(), ex.getMessage());
    }

    private SettleSummary settleAndEnqueueOutbox(
            PreparedReservation prep,
            String channelName,
            int promptTokens,
            int completionTokens,
            int totalTokens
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
        long latencyMs = (System.nanoTime() - prep.startNanos()) / 1_000_000L;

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
                "SUCCEEDED",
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
}
