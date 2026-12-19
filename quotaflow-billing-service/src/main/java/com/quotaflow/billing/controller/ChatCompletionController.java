package com.quotaflow.billing.controller;

import com.quotaflow.billing.service.ChatCompletionProxyService;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.common.openai.ChatCompletionRequest;
import com.quotaflow.common.openai.ChatCompletionResponse;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.IOException;

/**
 * OpenAI-compatible POST /v1/chat/completions endpoint supporting both JSON and SSE (stream=true).
 * Gateway validates the Bearer API Key and injects trusted X-Tenant-Id / X-Api-Key-Id / X-Request-Id headers.
 */
@RestController
public class ChatCompletionController {

    private final ChatCompletionProxyService proxyService;

    public ChatCompletionController(ChatCompletionProxyService proxyService) {
        this.proxyService = proxyService;
    }

    @PostMapping("/v1/chat/completions")
    public ResponseEntity<ChatCompletionResponse> chatCompletions(
            @RequestHeader(value = QuotaFlowConstants.HEADER_TENANT_ID, required = false) Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_API_KEY_ID, required = false) Long apiKeyId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_TPM_LIMIT, required = false, defaultValue = "60000") int tpmLimit,
            @RequestHeader(value = QuotaFlowConstants.HEADER_ALERT_THRESHOLD, required = false, defaultValue = "1000000") long alertThresholdMicroUsd,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @Valid @RequestBody ChatCompletionRequest request,
            HttpServletResponse httpResponse
    ) throws IOException {
        if (tenantId == null || apiKeyId == null) {
            throw new QuotaFlowException(ErrorCode.UNAUTHORIZED,
                    "Missing tenant identity headers; route requests through QuotaFlow Gateway");
        }

        int gatewayEstimatedPromptTokens = resolveGatewayEstimatedPromptTokens();

        if (Boolean.TRUE.equals(request.stream())) {
            ChatCompletionProxyService.PreparedReservation prep = proxyService.prepareReservation(
                    tenantId, apiKeyId, tpmLimit, gatewayEstimatedPromptTokens, alertThresholdMicroUsd, requestId, idempotencyKey, request
            );
            httpResponse.setStatus(HttpServletResponse.SC_OK);
            httpResponse.setContentType("text/event-stream;charset=UTF-8");
            httpResponse.setHeader("Cache-Control", "no-cache");
            httpResponse.setHeader("X-Accel-Buffering", "no");
            httpResponse.setHeader(QuotaFlowConstants.HEADER_REQUEST_ID, prep.requestId());
            ChatCompletionProxyService.StreamSettlementOutcome outcome =
                    proxyService.executeStreamingCompletion(prep, request, httpResponse.getOutputStream());
            if (!outcome.clientDisconnected()) {
                httpResponse.flushBuffer();
            }
            return null;
        }

        ChatCompletionProxyService.ProxyExecutionResult result = proxyService.executeChatCompletion(
                tenantId,
                apiKeyId,
                tpmLimit,
                gatewayEstimatedPromptTokens,
                alertThresholdMicroUsd,
                requestId,
                idempotencyKey,
                request
        );

        return ResponseEntity.ok()
                .header(QuotaFlowConstants.HEADER_REQUEST_ID, result.requestId())
                .header(QuotaFlowConstants.HEADER_CHANNEL, result.channelName())
                .header(QuotaFlowConstants.HEADER_COST_MICRO_USD, String.valueOf(result.actualCostMicroUsd()))
                .header(QuotaFlowConstants.HEADER_BALANCE_MICRO_USD, String.valueOf(result.balanceAfterMicroUsd()))
                .body(result.response());
    }

    private int resolveGatewayEstimatedPromptTokens() {
        try {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
                String val = attrs.getRequest().getHeader(QuotaFlowConstants.HEADER_ESTIMATED_PROMPT_TOKENS);
                if (val != null && !val.isBlank()) {
                    return Math.max(0, Integer.parseInt(val.trim()));
                }
            }
        } catch (Exception ignored) {
        }
        return 0;
    }
}
