package com.quotaflow.billing.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quotaflow.billing.service.upstream.MockUpstreamTransport;
import com.quotaflow.billing.service.upstream.RealHttpUpstreamTransport;
import com.quotaflow.billing.service.upstream.SseStreamRelay;
import com.quotaflow.common.api.ErrorCode;
import com.quotaflow.common.api.QuotaFlowException;
import com.quotaflow.common.dto.UpstreamChannelInfo;
import com.quotaflow.common.openai.ChatCompletionRequest;
import com.quotaflow.common.openai.ChatCompletionResponse;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.OutputStream;
import java.util.List;

/**
 * Coordinates failover across prioritized upstream LLM channels using a Redis 3-state circuit breaker.
 * Delegates transport execution to {@link MockUpstreamTransport} and pooled {@link RealHttpUpstreamTransport}.
 */
@Component
public class UpstreamProxyClient {

    private static final Logger log = LoggerFactory.getLogger(UpstreamProxyClient.class);

    private final ChannelHealthTracker healthTracker;
    private final MockUpstreamTransport mockTransport;
    private final RealHttpUpstreamTransport httpTransport;

    public UpstreamProxyClient() {
        this(null, new ObjectMapper());
    }

    @Autowired
    public UpstreamProxyClient(ChannelHealthTracker healthTracker, ObjectMapper objectMapper) {
        this.healthTracker = healthTracker;
        ObjectMapper effectiveMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.mockTransport = new MockUpstreamTransport(effectiveMapper);
        this.httpTransport = new RealHttpUpstreamTransport(effectiveMapper, new SseStreamRelay(effectiveMapper));
    }

    public UpstreamCallResult invokeWithFailover(
            List<UpstreamChannelInfo> channels,
            ChatCompletionRequest request,
            String requestId
    ) {
        return executeWithFailover(
                channels,
                requestId,
                "All upstream channels are currently circuit-broken (OPEN/HALF_OPEN probe in flight)",
                channel -> {
                    ChatCompletionResponse response = channel.baseUrl().startsWith("mock://")
                            ? mockTransport.invoke(channel, request, requestId)
                            : httpTransport.invoke(channel, request);
                    return new UpstreamCallResult(channel.name(), response);
                }
        );
    }

    /**
     * Streams OpenAI SSE chunks directly to the HTTP output stream and returns exact token usage for settlement.
     */
    public StreamCallResult streamWithFailover(
            List<UpstreamChannelInfo> channels,
            ChatCompletionRequest request,
            String requestId,
            OutputStream outputStream
    ) {
        return executeWithFailover(
                channels,
                requestId,
                "All streaming upstream channels are currently circuit-broken",
                channel -> channel.baseUrl().startsWith("mock://")
                        ? mockTransport.stream(channel, request, requestId, outputStream)
                        : httpTransport.stream(channel, request, outputStream)
        );
    }

    private <T> T executeWithFailover(
            List<UpstreamChannelInfo> channels,
            String requestId,
            String allBrokenMessage,
            ChannelCall<T> call
    ) {
        List<UpstreamChannelInfo> enabled = requireEnabledChannels(channels);
        Exception lastError = null;
        boolean triedAny = false;
        // Lazily acquire permits in priority order so healthy primary does NOT consume backup's HALF_OPEN probe lease
        for (UpstreamChannelInfo channel : enabled) {
            if (!acquireChannelPermit(channel, requestId)) {
                continue;
            }
            triedAny = true;
            try {
                T result = call.execute(channel);
                if (healthTracker != null) {
                    healthTracker.recordSuccess(channel.channelId());
                }
                return result;
            } catch (ClientDisconnectDuringStreamException disconnect) {
                // Client closed SSE socket mid-stream: upstream is healthy! Do NOT penalize circuit breaker or failover.
                if (healthTracker != null) {
                    healthTracker.recordSuccess(channel.channelId());
                }
                throw disconnect;
            } catch (MidStreamUpstreamAbortException midAbort) {
                // Chunks were already flushed to client: penalize failing upstream but NEVER splice a backup stream!
                if (healthTracker != null) {
                    healthTracker.recordFailure(channel.channelId(), channel.name());
                }
                throw midAbort;
            } catch (Exception ex) {
                lastError = ex;
                if (healthTracker != null) {
                    healthTracker.recordFailure(channel.channelId(), channel.name());
                }
                log.warn("Upstream channel '{}' failed for requestId={}, trying next fallback channel: {}",
                        channel.name(), requestId, ex.getMessage());
            }
        }
        if (!triedAny) {
            throw new QuotaFlowException(ErrorCode.UPSTREAM_UNAVAILABLE, allBrokenMessage);
        }
        String detail = lastError == null ? "No channel succeeded" : lastError.getMessage();
        throw new QuotaFlowException(ErrorCode.UPSTREAM_UNAVAILABLE, "All upstream channels failed: " + detail);
    }

    private List<UpstreamChannelInfo> requireEnabledChannels(List<UpstreamChannelInfo> channels) {
        if (channels == null || channels.isEmpty()) {
            throw new QuotaFlowException(ErrorCode.UPSTREAM_UNAVAILABLE, "No enabled upstream channels configured");
        }
        List<UpstreamChannelInfo> enabled = channels.stream().filter(UpstreamChannelInfo::enabled).toList();
        if (enabled.isEmpty()) {
            throw new QuotaFlowException(ErrorCode.UPSTREAM_UNAVAILABLE, "No enabled upstream channels configured");
        }
        return enabled;
    }

    private boolean acquireChannelPermit(UpstreamChannelInfo ch, String requestId) {
        if (healthTracker == null) {
            return true;
        }
        ChannelHealthTracker.RoutePermit permit = healthTracker.tryAcquirePermit(ch.channelId(), ch.name(), requestId);
        return permit == ChannelHealthTracker.RoutePermit.ALLOW_CLOSED
                || permit == ChannelHealthTracker.RoutePermit.ALLOW_HALF_OPEN_PROBE;
    }

    @PreDestroy
    public void shutdown() {
        httpTransport.close();
    }

    @FunctionalInterface
    private interface ChannelCall<T> {
        T execute(UpstreamChannelInfo channel) throws Exception;
    }

    public record UpstreamCallResult(String channelName, ChatCompletionResponse response) {}

    public record StreamCallResult(String channelName, int promptTokens, int completionTokens, int totalTokens) {}
}
